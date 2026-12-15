package org.skepsun.kototoro.aiagent.domain

import dagger.Reusable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.skepsun.kototoro.core.network.BaseHttpClient
import org.skepsun.kototoro.parsers.util.await
import java.io.IOException
import javax.inject.Inject

/**
 * Minimal OpenAI-compatible chat-completions client. Works with OpenAI, OpenRouter, OpenCode Zen,
 * llama.cpp/Ollama/LM Studio on the LAN, and any other endpoint exposing
 * `POST {base}/chat/completions` (with function/tool calling) and `GET {base}/models`.
 */
@Reusable
class AiChatClient @Inject constructor(
    @BaseHttpClient private val httpClient: OkHttpClient,
) {

    suspend fun chatCompletion(
        baseUrl: String,
        apiKey: String,
        model: String,
        messages: JsonArray,
        tools: JsonArray?,
    ): JsonObject = withContext(Dispatchers.IO) {
        val body = buildJsonObject {
            put("model", model)
            put("messages", messages)
            if (tools != null) put("tools", tools)
            // No temperature: several reasoning models reject non-default temperatures.
        }
        val request = requestBuilder(chatCompletionsUrl(baseUrl), apiKey)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        httpClient.newCall(request).await().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("AI endpoint HTTP ${response.code}: ${text.take(300)}")
            }
            parseJsonObject(text)
        }
    }

    suspend fun listModels(baseUrl: String, apiKey: String): List<String> = withContext(Dispatchers.IO) {
        val request = requestBuilder(modelsUrl(baseUrl), apiKey).get().build()
        httpClient.newCall(request).await().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("AI endpoint HTTP ${response.code}: ${text.take(300)}")
            }
            val root = parseJsonObject(text)
            root["data"]?.jsonArray.orEmpty().mapNotNull { item ->
                (item as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull
            }
        }
    }

    private fun requestBuilder(url: String, apiKey: String): Request.Builder =
        Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .apply {
                if (apiKey.isNotBlank()) header("Authorization", "Bearer $apiKey")
            }

    private fun parseJsonObject(text: String): JsonObject {
        val element = runCatching { Json.parseToJsonElement(text) }.getOrElse {
            throw IOException("AI endpoint returned non-JSON response: ${text.take(200)}")
        }
        return element as? JsonObject ?: throw IOException("AI endpoint returned unexpected JSON: ${text.take(200)}")
    }

    companion object {
        fun chatCompletionsUrl(baseUrl: String): String {
            val base = baseUrl.trim().trimEnd('/')
            return when {
                base.isEmpty() -> "https://api.openai.com/v1/chat/completions"
                base.endsWith("/chat/completions") -> base
                base.endsWith("/v1") -> "$base/chat/completions"
                else -> "$base/v1/chat/completions"
            }
        }

        fun modelsUrl(baseUrl: String): String {
            val base = baseUrl.trim().trimEnd('/')
            return when {
                base.isEmpty() -> "https://opencode.ai/inference/v1/models"
                // OpenCode Console inference API lists models one level up from the OpenAI surface.
                "/inference/openai/v1" in base -> base.replace("/inference/openai/v1", "/inference/v1") + "/models"
                base.endsWith("/chat/completions") -> base.removeSuffix("/chat/completions") + "/models"
                base.endsWith("/v1") -> "$base/models"
                else -> "$base/v1/models"
            }
        }
    }

    /** First assistant message object of a chat-completions response. */
    fun firstMessage(response: JsonObject): JsonObject {
        val choices = response["choices"]?.jsonArray
            ?: throw IOException("AI response has no choices: ${response.toString().take(300)}")
        val first = choices.firstOrNull()?.jsonObject
            ?: throw IOException("AI response has empty choices")
        return first["message"]?.jsonObject ?: throw IOException("AI response has no message")
    }
}
