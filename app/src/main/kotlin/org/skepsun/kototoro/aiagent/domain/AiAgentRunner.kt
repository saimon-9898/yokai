package org.skepsun.kototoro.aiagent.domain

import dagger.Reusable
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.skepsun.kototoro.core.prefs.AppSettings
import javax.inject.Inject

data class AiChatMessage(
    val role: String,
    val content: String,
    val toolCallId: String? = null,
    val toolCalls: JsonArray? = null,
    val name: String? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("role", role)
        put("content", content)
        toolCallId?.let { put("tool_call_id", it) }
        name?.let { put("name", it) }
        toolCalls?.let { put("tool_calls", it) }
    }
}

/**
 * Tool-calling loop behind the in-app AI agent chat: sends the conversation to the configured
 * OpenAI-compatible endpoint, executes any tool calls the model requests against the real app
 * repositories ([AiTools]), feeds results back, and repeats until the model answers directly.
 * Write tools go through [confirm] first when the user enabled action confirmation.
 */
@Reusable
class AiAgentRunner @Inject constructor(
    private val settings: AppSettings,
    private val client: AiChatClient,
    private val tools: AiTools,
    private val serverClient: OpenCodeServerClient,
) {

    suspend fun run(
        history: MutableList<AiChatMessage>,
        onStatus: (String) -> Unit = {},
        onToolEvent: (toolName: String, resultPreview: String) -> Unit = { _, _ -> },
        confirm: suspend (tool: AiToolDef, args: JsonObject) -> Boolean = { _, _ -> true },
    ): String {
        if (settings.aiBackendType == "opencode_server") {
            // The OpenCode server agent owns the conversation (and its own tools, incl. MCP);
            // the phone-side tool loop and write confirmations do not apply in this mode.
            val text = history.lastOrNull { it.role == "user" }?.content.orEmpty()
            val (providerId, modelId) = parseServerModel(settings.aiServerModel)
            val reply = serverClient.chat(
                serverUrl = settings.aiServerUrl,
                password = settings.aiServerPassword,
                modelProviderId = providerId,
                modelId = modelId,
                text = text,
                onStatus = onStatus,
            )
            history += AiChatMessage(role = "assistant", content = reply)
            return reply
        }
        val model = settings.aiAgentModel.ifBlank {
            throw IllegalStateException("No AI model configured. Open AI agent settings and set a model (or test the connection to list models).")
        }
        if (history.none { it.role == "system" }) {
            history.add(0, AiChatMessage(role = "system", content = SYSTEM_PROMPT))
        }
        val toolDefs = tools.definitions()
        val toolsJson = buildJsonArray {
            toolDefs.forEach { def ->
                add(buildJsonObject {
                    put("type", "function")
                    put("function", buildJsonObject {
                        put("name", def.name)
                        put("description", def.description)
                        put("parameters", def.inputSchema)
                    })
                })
            }
        }
        repeat(MAX_TOOL_ROUNDS) {
            onStatus("Thinking…")
            val response = client.chatCompletion(
                baseUrl = settings.aiAgentApiBaseUrl,
                apiKey = settings.aiAgentApiKey,
                model = model,
                messages = JsonArray(history.map { it.toJson() }),
                tools = toolsJson,
            )
            val message = client.firstMessage(response)
            val content = (message["content"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val toolCalls = message["tool_calls"] as? JsonArray
            history += AiChatMessage(role = "assistant", content = content, toolCalls = toolCalls)
            if (toolCalls.isNullOrEmpty()) {
                return content.ifBlank { "(The model returned an empty reply.)" }
            }
            for (call in toolCalls) {
                val callObject = call as? JsonObject ?: continue
                val function = callObject["function"]?.jsonObject
                val toolName = function?.get("name")?.jsonPrimitive?.contentOrNull.orEmpty()
                val callId = callObject["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val args = parseArgs(function?.get("arguments")?.jsonPrimitive?.contentOrNull)
                val def = toolDefs.firstOrNull { it.name == toolName }
                onStatus("Running $toolName…")
                val allowed = def != null && (!def.write || !settings.aiAgentConfirmActions || confirm(def, args))
                val resultText = when {
                    def == null -> "Unknown tool: $toolName"
                    !allowed -> "The user denied this action. Do not retry it; explain what was not done and ask how to proceed."
                    else -> runCatching { tools.execute(toolName, args) }.fold(
                        onSuccess = { it },
                        onFailure = { error ->
                            if (error is CancellationException) throw error
                            "Tool error in $toolName: ${error.message ?: error.javaClass.simpleName}"
                        },
                    )
                }
                onToolEvent(toolName, resultText)
                history += AiChatMessage(role = "tool", content = resultText, toolCallId = callId, name = toolName)
            }
        }
        return "Stopped after $MAX_TOOL_ROUNDS tool rounds without a final answer. Ask me to continue or narrow the request."
    }

    private fun parseServerModel(value: String): Pair<String, String> {
        val trimmed = value.trim()
        val slash = trimmed.indexOf('/')
        return if (slash > 0) {
            trimmed.substring(0, slash) to trimmed.substring(slash + 1)
        } else {
            "opencode" to trimmed.ifBlank { "muse-ember-1.1-free" }
        }
    }

    private fun parseArgs(argumentsJson: String?): JsonObject {
        if (argumentsJson.isNullOrBlank()) return JsonObject(emptyMap())
        val element = runCatching { Json.parseToJsonElement(argumentsJson) }.getOrNull()
        return element as? JsonObject ?: JsonObject(emptyMap())
    }

    private companion object {
        const val MAX_TOOL_ROUNDS = 10
        const val SYSTEM_PROMPT =
            "You are the AI agent inside the Yokai manga/novel/video reader app, chatting with the user " +
                "in the app. You can act on the app through the provided tools: search the library and online " +
                "sources, read title details and chapter lists, add/remove favourites, download chapters, " +
                "cancel downloads, and inspect reading progress and storage folders. " +
                "Prefer tools over guessing: search before claiming something does or does not exist, and pass " +
                "content_id values only from tool results. When a request is ambiguous (several matching titles), " +
                "ask a short clarifying question instead of acting. Write actions may need the user's confirmation; " +
                "a denied action must be reported honestly, not retried silently. Answer in the user's language, " +
                "concisely, with titles/chapter numbers when relevant."
    }
}
