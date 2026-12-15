package org.skepsun.kototoro.aiagent.domain

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OpenCodeServerClientTest {

    private fun messages(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test
    fun `normalize strips trailing slash and api suffix`() {
        assertEquals("http://127.0.0.1:4096", OpenCodeServerClient.normalizeBaseUrl("http://127.0.0.1:4096/"))
        assertEquals("http://127.0.0.1:4096", OpenCodeServerClient.normalizeBaseUrl("http://127.0.0.1:4096/api"))
        assertEquals("http://127.0.0.1:4096", OpenCodeServerClient.normalizeBaseUrl("http://127.0.0.1:4096/api/"))
    }

    @Test
    fun `parse session id from create response`() {
        val response = messages("""{"data":{"id":"ses_123","title":"Yokai AI chat"}}""")
        assertEquals("ses_123", OpenCodeServerClient.parseSessionId(response))
    }

    @Test
    fun `extract returns pending while assistant is streaming`() {
        val response = messages(
            """{"data":[{"type":"assistant","time":{"created":2000},"finish":null,"content":[]}]}""",
        )
        assertTrue(OpenCodeServerClient.extractAssistantReply(response, promptCreatedAt = 1000) is AssistantReply.Pending)
    }

    @Test
    fun `extract returns completed assistant text at or after prompt`() {
        val response = messages(
            """
            {"data":[
              {"type":"assistant","time":{"created":500,"completed":900},"finish":"stop","content":[{"type":"text","text":"old reply"}]},
              {"type":"assistant","time":{"created":2000,"completed":2600},"finish":"stop","content":[{"type":"reasoning","text":"thinking"},{"type":"text","text":"pong"}]}
            ]}
            """.trimIndent(),
        )
        val reply = OpenCodeServerClient.extractAssistantReply(response, promptCreatedAt = 1000)
        assertEquals(AssistantReply.Done("pong"), reply)
    }

    @Test
    fun `extract surfaces provider errors as failure`() {
        val response = messages(
            """{"data":[{"type":"assistant","time":{"created":2000,"completed":2600},"finish":"error","error":{"message":"provider auth failed"},"content":[]}]}""",
        )
        val reply = OpenCodeServerClient.extractAssistantReply(response, promptCreatedAt = 1000)
        assertEquals(AssistantReply.Failed("provider auth failed"), reply)
    }
}
