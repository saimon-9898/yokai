package org.skepsun.kototoro.aiagent.mcp

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.aiagent.domain.AiChatClient
import org.skepsun.kototoro.aiagent.domain.AiToolDef

class AiMcpProtocolTest {

    private val tools = listOf(
        AiToolDef(
            name = "list_library",
            description = "list",
            inputSchema = buildJsonObject { put("type", "object") },
        ),
    )

    private suspend fun handle(request: JsonObject) = AiMcpProtocol.handle(
        request = request,
        serverVersion = "test-1",
        tools = tools,
    ) { name, args ->
        """{"echo":"$name","arg":${args["q"]?.jsonPrimitive?.content}}"""
    }

    @Test
    fun `initialize negotiates protocol and reports server info`() = runBlocking {
        val response = handle(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", 1)
                put("method", "initialize")
                put("params", buildJsonObject { put("protocolVersion", "2025-03-26") })
            },
        )
        assertNotNull(response)
        assertEquals(1L, response!!["id"]?.jsonPrimitive?.longOrNull)
        val result = response["result"]?.jsonObject
        assertEquals("2025-03-26", result?.get("protocolVersion")?.jsonPrimitive?.content)
        assertEquals(
            AiMcpProtocol.SERVER_NAME,
            result?.get("serverInfo")?.jsonObject?.get("name")?.jsonPrimitive?.content,
        )
    }

    @Test
    fun `tools list exposes definitions with schemas`() = runBlocking {
        val response = handle(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", "abc")
                put("method", "tools/list")
            },
        )!!
        val toolsArray = response["result"]?.jsonObject?.get("tools")?.jsonArray
        assertEquals(1, toolsArray?.size)
        assertEquals("list_library", toolsArray?.first()?.jsonObject?.get("name")?.jsonPrimitive?.content)
        assertNotNull(toolsArray?.first()?.jsonObject?.get("inputSchema"))
    }

    @Test
    fun `tools call executes and wraps text content`() = runBlocking {
        val response = handle(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", 7)
                put("method", "tools/call")
                put(
                    "params",
                    buildJsonObject {
                        put("name", "list_library")
                        put("arguments", buildJsonObject { put("q", "naruto") })
                    },
                )
            },
        )!!
        val result = response["result"]?.jsonObject
        val text = result?.get("content")?.jsonArray?.first()?.jsonObject?.get("text")?.jsonPrimitive?.content
        assertTrue(text?.contains("naruto") == true, text)
        assertEquals(false, result?.get("isError")?.jsonPrimitive?.content.toBoolean())
    }

    @Test
    fun `unknown method is a JSON-RPC error and notifications get no response`() = runBlocking {
        val response = handle(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", 9)
                put("method", "resources/list")
            },
        )!!
        assertEquals(-32601, response["error"]?.jsonObject?.get("code")?.jsonPrimitive?.intOrNull)

        val notification = handle(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("method", "notifications/initialized")
            },
        )
        assertNull(notification)
    }

    @Test
    fun `chat completions url normalization covers provider shapes`() {
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            AiChatClient.chatCompletionsUrl("https://api.openai.com/v1"),
        )
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            AiChatClient.chatCompletionsUrl("https://api.openai.com/v1/chat/completions"),
        )
        assertEquals(
            "http://192.168.1.20:1234/v1/chat/completions",
            AiChatClient.chatCompletionsUrl("http://192.168.1.20:1234"),
        )
        assertEquals(
            "http://192.168.1.20:1234/v1/models",
            AiChatClient.modelsUrl("http://192.168.1.20:1234/v1"),
        )
        // OpenCode Console (Zen): chat completions under /inference/openai/v1, models at /inference/v1/models
        assertEquals(
            "https://opencode.ai/inference/openai/v1/chat/completions",
            AiChatClient.chatCompletionsUrl("https://opencode.ai/inference/openai/v1"),
        )
        assertEquals(
            "https://opencode.ai/inference/v1/models",
            AiChatClient.modelsUrl("https://opencode.ai/inference/openai/v1"),
        )
    }
}
