package org.skepsun.kototoro.aiagent.domain

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.skepsun.kototoro.core.network.BaseHttpClient
import org.skepsun.kototoro.parsers.util.await
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** Outcome of scanning a session's message list for the reply to a prompt. */
sealed interface AssistantReply {
    data object Pending : AssistantReply
    data class Done(val text: String) : AssistantReply
    data class Failed(val message: String) : AssistantReply
}

/**
 * Client for a local/remote OpenCode server's session API (v2 HttpApi):
 * `POST /api/session` → `POST /api/session/{id}/prompt` → poll
 * `GET /api/session/{id}/message` until the assistant reply completes.
 * The OpenCode agent on that server runs its own tools (including this app's MCP
 * tools when configured there), so no local tool loop happens on the phone.
 * One session is reused per server URL, giving a continuous conversation.
 */
@Singleton
class OpenCodeServerClient @Inject constructor(
    @BaseHttpClient private val httpClient: OkHttpClient,
) {

    @Volatile
    private var sessionId: String? = null

    @Volatile
    private var sessionBaseUrl: String? = null

    suspend fun chat(
        serverUrl: String,
        password: String,
        modelProviderId: String,
        modelId: String,
        text: String,
        onStatus: (String) -> Unit = {},
    ): String {
        val base = normalizeBaseUrl(serverUrl)
        val sid = sessionId?.takeIf { sessionBaseUrl == base }
            ?: createSession(base, password, modelProviderId, modelId).also {
                sessionId = it
                sessionBaseUrl = base
            }
        onStatus("Sending to OpenCode…")
        val promptCreatedAt = try {
            prompt(base, password, sid, text)
        } catch (e: IOException) {
            if (!e.message.orEmpty().startsWith("HTTP 404")) throw e
            // Session unknown to a restarted server: recreate once and resend.
            val fresh = createSession(base, password, modelProviderId, modelId).also {
                sessionId = it
                sessionBaseUrl = base
            }
            prompt(base, password, fresh, text)
        }
        return awaitReply(base, password, sid, promptCreatedAt, onStatus)
    }

    /** Lists existing sessions on the server; used by the settings "Test connection" action. */
    suspend fun ping(serverUrl: String, password: String): Int {
        val response = request(normalizeBaseUrl(serverUrl), password, "GET", "/api/session", null)
        return (response["data"] as? JsonArray)?.size ?: 0
    }

    private suspend fun createSession(
        base: String,
        password: String,
        modelProviderId: String,
        modelId: String,
    ): String {
        val withModel = buildJsonObject {
            put("title", "Yokai AI chat")
            put("model", buildJsonObject {
                put("id", modelId)
                put("providerID", modelProviderId)
            })
        }
        val response = request(base, password, "POST", "/api/session", withModel)
        parseSessionId(response)?.let { return it }
        // Model ref rejected (unknown model on that server): create plain and let the
        // server fall back to its configured default model.
        val plain = request(
            base, password, "POST", "/api/session",
            buildJsonObject { put("title", "Yokai AI chat") },
        )
        return parseSessionId(plain) ?: throw IOException("OpenCode server did not return a session id")
    }

    private suspend fun prompt(base: String, password: String, sessionId: String, text: String): Long {
        val body = buildJsonObject { put("text", text) }
        val response = request(base, password, "POST", "/api/session/$sessionId/prompt", body)
        val data = response["data"] as? JsonObject
        return data?.get("time")?.let { (it as? JsonObject)?.get("created")?.jsonPrimitive?.longOrNull } ?: 0L
    }

    private suspend fun awaitReply(
        base: String,
        password: String,
        sessionId: String,
        promptCreatedAt: Long,
        onStatus: (String) -> Unit,
    ): String {
        val deadline = System.currentTimeMillis() + REPLY_TIMEOUT_MS
        var waitedStatus = false
        while (System.currentTimeMillis() < deadline) {
            val messages = request(base, password, "GET", "/api/session/$sessionId/message", null)
            when (val reply = extractAssistantReply(messages, promptCreatedAt)) {
                is AssistantReply.Done -> return reply.text
                is AssistantReply.Failed -> throw IOException(reply.message)
                AssistantReply.Pending -> {
                    if (!waitedStatus) {
                        onStatus("Waiting for OpenCode to reply…")
                        waitedStatus = true
                    }
                }
            }
            delay(POLL_INTERVAL_MS)
        }
        throw IOException("Timed out waiting for the OpenCode reply (3 minutes). Is the server still running?")
    }

    private suspend fun request(
        base: String,
        password: String,
        method: String,
        path: String,
        body: JsonObject?,
    ): JsonObject = withContext(Dispatchers.IO) {
        val builder = Request.Builder()
            .url(base + path)
            .header("Accept", "application/json")
        if (password.isNotBlank()) {
            val credentials = android.util.Base64.encodeToString(
                "opencode:$password".toByteArray(Charsets.UTF_8),
                android.util.Base64.NO_WRAP,
            )
            builder.header("Authorization", "Basic $credentials")
        }
        if (body != null) {
            builder.method(method, body.toString().toRequestBody("application/json".toMediaType()))
        } else {
            builder.method(method, null)
        }
        httpClient.newCall(builder.build()).await().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code}: ${text.take(300)}")
            }
            runCatching { kotlinx.serialization.json.Json.parseToJsonElement(text) as? JsonObject }
                .getOrNull() ?: throw IOException("OpenCode server returned non-JSON response: ${text.take(200)}")
        }
    }

    companion object {
        const val REPLY_TIMEOUT_MS = 180_000L
        const val POLL_INTERVAL_MS = 2_500L

        fun normalizeBaseUrl(serverUrl: String): String {
            var base = serverUrl.trim().trimEnd('/')
            if (base.endsWith("/api")) base = base.removeSuffix("/api")
            return base
        }

        fun parseSessionId(response: JsonObject): String? {
            val data = response["data"] as? JsonObject ?: return null
            return data["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        }

        /**
         * Scans a `GET /api/session/{id}/message` payload for the first completed assistant
         * reply created at/after [promptCreatedAt]. Pure function (unit-tested).
         */
        fun extractAssistantReply(messagesResponse: JsonObject, promptCreatedAt: Long): AssistantReply {
            val items = messagesResponse["data"] as? JsonArray ?: return AssistantReply.Pending
            var firstFailure: String? = null
            for (item in items) {
                val message = item as? JsonObject ?: continue
                if (message["type"]?.jsonPrimitive?.contentOrNull != "assistant") continue
                val time = message["time"] as? JsonObject
                val created = time?.get("created")?.jsonPrimitive?.longOrNull ?: 0L
                if (created < promptCreatedAt) continue
                val completed = time?.get("completed")?.jsonPrimitive?.longOrNull
                if (completed == null) continue // still streaming
                val error = (message["error"] as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull
                if (message["finish"]?.jsonPrimitive?.contentOrNull == "error" || error != null) {
                    if (firstFailure == null) firstFailure = error ?: "OpenCode session error"
                    continue
                }
                val content = message["content"] as? JsonArray ?: continue
                val text = content.mapNotNull { part ->
                    val obj = part as? JsonObject ?: return@mapNotNull null
                    if (obj["type"]?.jsonPrimitive?.contentOrNull == "text") {
                        obj["text"]?.jsonPrimitive?.contentOrNull
                    } else {
                        null
                    }
                }.joinToString("\n").trim()
                if (text.isNotBlank()) return AssistantReply.Done(text)
            }
            return if (firstFailure != null) AssistantReply.Failed(firstFailure) else AssistantReply.Pending
        }
    }
}
