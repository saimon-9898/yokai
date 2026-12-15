package org.skepsun.kototoro.aiagent.mcp

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.skepsun.kototoro.aiagent.domain.AiToolDef
import org.skepsun.kototoro.aiagent.domain.AiTools
import org.skepsun.kototoro.core.prefs.AppSettings
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.ServerSocket
import java.net.Socket
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Stateless Model Context Protocol (streamable HTTP) core: request JSON in, response JSON (or
 * `null` for notifications) out. Kept free of Android/socket types so it is unit-testable.
 */
object AiMcpProtocol {

    const val PROTOCOL_VERSION = "2025-03-26"
    const val SERVER_NAME = "yokai-ai-agent"

    suspend fun handle(
        request: JsonObject,
        serverVersion: String,
        tools: List<AiToolDef>,
        execute: suspend (toolName: String, args: JsonObject) -> String,
    ): JsonObject? {
        val method = request["method"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val id = request["id"] ?: return null // notification: never respond
        return try {
            val result = when (method) {
                "initialize" -> initializeResult(request, serverVersion)
                "ping" -> buildJsonObject {}
                "tools/list" -> buildJsonObject {
                    putJsonArray("tools") { tools.forEach { add(toolJson(it)) } }
                }
                "tools/call" -> callTool(request, execute)
                else -> return errorResult(id, -32601, "Method not found: $method")
            }
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("result", result)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            errorResult(id, -32603, "Internal error: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    fun parseRequest(text: String): JsonObject {
        val element = Json.parseToJsonElement(text)
        return element as? JsonObject ?: throw IllegalArgumentException("Request must be a JSON object")
    }

    fun errorResult(id: kotlinx.serialization.json.JsonElement, code: Int, message: String): JsonObject =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("error", buildJsonObject {
                put("code", code)
                put("message", message)
            })
        }

    private fun initializeResult(request: JsonObject, serverVersion: String): JsonObject {
        val requestedVersion = request["params"]?.jsonObject
            ?.get("protocolVersion")?.jsonPrimitive?.contentOrNull
        return buildJsonObject {
            put("protocolVersion", requestedVersion ?: PROTOCOL_VERSION)
            put("capabilities", buildJsonObject {
                put("tools", buildJsonObject {})
            })
            put("serverInfo", buildJsonObject {
                put("name", SERVER_NAME)
                put("version", serverVersion)
            })
            put(
                "instructions",
                "This MCP server controls the Yokai reader app on the user's phone: search the library and " +
                    "online sources, inspect titles/chapters, manage favourites and downloads, and read " +
                    "progress/storage info. Prefer search/list tools before acting on a title.",
            )
        }
    }

    private suspend fun callTool(
        request: JsonObject,
        execute: suspend (toolName: String, args: JsonObject) -> String,
    ): JsonObject {
        val params = request["params"]?.jsonObject
            ?: throw IllegalArgumentException("Missing params")
        val name = params["name"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("Missing tool name")
        val args = params["arguments"] as? JsonObject ?: JsonObject(emptyMap())
        val (text, isError) = try {
            execute(name, args) to false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            ("${e.javaClass.simpleName}: ${e.message ?: "tool failed"}") to true
        }
        return buildJsonObject {
            putJsonArray("content") {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", text)
                })
            }
            put("isError", isError)
        }
    }

    private fun toolJson(def: AiToolDef): JsonObject = buildJsonObject {
        put("name", def.name)
        put("description", def.description)
        put("inputSchema", def.inputSchema)
    }
}

/**
 * Tiny HTTP server exposing the app to external MCP clients (OpenCode on a PC, Claude, ...) over
 * the LAN at `http://<phone-ip>:<port>/mcp`. Raw sockets on purpose: no new dependency, and the
 * MCP surface needed is a handful of JSON-RPC methods. Bearer-token auth is mandatory.
 * The server runs while the app process lives; it is started from app settings / AI chat screen.
 */
@Singleton
class AiMcpServer @Inject constructor(
    private val settings: AppSettings,
    private val tools: AiTools,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    var isRunning: Boolean = false
        private set

    @Synchronized
    fun start() {
        if (isRunning) return
        val port = settings.aiMcpPort
        val socket = ServerSocket(port)
        serverSocket = socket
        isRunning = true
        Log.i(TAG, "MCP server listening on port $port")
        scope.launch {
            try {
                while (isRunning) {
                    val client = socket.accept()
                    launch { handleClient(client) }
                }
            } catch (e: Throwable) {
                if (isRunning) Log.w(TAG, "MCP accept loop stopped: ${e.message}")
            }
        }
    }

    @Synchronized
    fun stop() {
        isRunning = false
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private suspend fun handleClient(client: Socket) {
        client.use { socket ->
            socket.soTimeout = 30_000
            runCatching {
                val input = BufferedInputStream(socket.getInputStream())
                val headBytes = readHeaderBlock(input) ?: return@runCatching
                val head = headBytes.decodeToString()
                val lines = head.lines()
                val requestLine = lines.firstOrNull().orEmpty().split(" ").filter(String::isNotBlank)
                if (requestLine.size < 2) return@runCatching
                val method = requestLine[0]
                val rawPath = requestLine[1]
                val headers = lines.drop(1).mapNotNull { line ->
                    val idx = line.indexOf(':')
                    if (idx <= 0) null else line.substring(0, idx).trim().lowercase() to line.substring(idx + 1).trim()
                }.toMap()
                val path = rawPath.substringBefore('?')
                val output = BufferedOutputStream(socket.getOutputStream())
                when {
                    path == "/health" && method == "GET" -> {
                        respond(output, 200, "OK", healthJson())
                    }
                    path == "/mcp" || path == "/" -> {
                        if (method != "POST") {
                            respond(output, 405, "Method Not Allowed", mcpErrorJson("Only POST is supported on /mcp"))
                            return@runCatching
                        }
                        if (!isAuthorized(headers, rawPath)) {
                            respond(output, 401, "Unauthorized", mcpErrorJson("Missing or invalid MCP token"))
                            return@runCatching
                        }
                        if (headers["transfer-encoding"]?.contains("chunked") == true) {
                            respond(output, 411, "Length Required", mcpErrorJson("Chunked transfer encoding is not supported; send Content-Length"))
                            return@runCatching
                        }
                        val length = headers["content-length"]?.toIntOrNull() ?: 0
                        val body = ByteArray(length).also { buffer ->
                            var read = 0
                            while (read < length) {
                                val n = input.read(buffer, read, length - read)
                                if (n < 0) break
                                read += n
                            }
                        }.decodeToString()
                        val responseJson = runCatching {
                            val request = AiMcpProtocol.parseRequest(body)
                            AiMcpProtocol.handle(request, org.skepsun.kototoro.BuildConfig.VERSION_NAME, tools.definitions()) { name, args ->
                                tools.execute(name, args)
                            }
                        }.fold(
                            onSuccess = { it },
                            onFailure = { error ->
                                AiMcpProtocol.errorResult(
                                    kotlinx.serialization.json.JsonNull,
                                    -32700,
                                    "Parse error: ${error.message ?: error.javaClass.simpleName}",
                                )
                            },
                        )
                        if (responseJson == null) {
                            respond(output, 202, "Accepted", "")
                        } else {
                            respond(output, 200, "OK", responseJson.toString())
                        }
                    }
                    else -> respond(output, 404, "Not Found", mcpErrorJson("Unknown path: $path"))
                }
                output.flush()
            }.onFailure { error ->
                Log.w(TAG, "MCP client handling failed: ${error.message}")
            }
        }
    }

    private fun readHeaderBlock(input: BufferedInputStream): ByteArray? {
        val buffer = mutableListOf<Byte>()
        var matched = 0 // progress matching "\r\n\r\n" (also tolerates "\n\n")
        while (buffer.size < MAX_HEADER_BYTES) {
            val byte = input.read()
            if (byte < 0) return if (buffer.isEmpty()) null else buffer.toByteArray()
            buffer += byte.toByte()
            matched = when {
                byte == '\r'.code -> if (matched == 0 || matched == 2) matched + 1 else 1
                byte == '\n'.code -> if (matched == 1 || matched == 3) matched + 1 else 0
                else -> 0
            }
            if (matched == 4) return buffer.toByteArray()
            if (matched == 2 && buffer.size >= 2 && buffer[buffer.size - 1] == '\n'.code.toByte() &&
                buffer.size >= 2 && buffer[buffer.size - 2] == '\n'.code.toByte()
            ) {
                return buffer.toByteArray()
            }
        }
        return buffer.toByteArray()
    }

    private fun isAuthorized(headers: Map<String, String>, rawPath: String): Boolean {
        val expected = settings.aiMcpToken
        if (expected.isBlank()) return false
        val fromHeader = headers["authorization"]?.removePrefix("Bearer")?.trim()
        val fromCustomHeader = headers["x-mcp-token"]
        val fromQuery = rawPath.substringAfter('?', "").split('&')
            .firstOrNull { it.startsWith("token=") }?.removePrefix("token=")
            ?.let { java.net.URLDecoder.decode(it, "UTF-8") }
        return expected == fromHeader || expected == fromCustomHeader || expected == fromQuery
    }

    private fun healthJson(): String = buildJsonObject {
        put("status", "ok")
        put("server", AiMcpProtocol.SERVER_NAME)
        put("tools", tools.definitions().size)
    }.toString()

    private fun mcpErrorJson(message: String): String = buildJsonObject {
        put("jsonrpc", "2.0")
        put("error", buildJsonObject {
            put("code", -32000)
            put("message", message)
        })
    }.toString()

    private fun respond(output: java.io.OutputStream, code: Int, reason: String, body: String) {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: application/json\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.US_ASCII))
        output.write(bodyBytes)
        output.flush()
    }

    private companion object {
        const val TAG = "AiMcpServer"
        const val MAX_HEADER_BYTES = 64 * 1024
    }
}
