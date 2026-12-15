package org.skepsun.kototoro.aiagent.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import org.skepsun.kototoro.aiagent.domain.AiAgentRunner
import org.skepsun.kototoro.aiagent.domain.AiChatClient
import org.skepsun.kototoro.aiagent.domain.AiChatMessage
import org.skepsun.kototoro.aiagent.domain.AiToolDef
import org.skepsun.kototoro.aiagent.mcp.AiMcpServer
import org.skepsun.kototoro.core.prefs.AppSettings
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.UUID
import javax.inject.Inject

@HiltViewModel
class AiAssistantViewModel @Inject constructor(
    private val settings: AppSettings,
    private val runner: AiAgentRunner,
    private val client: AiChatClient,
    private val serverClient: org.skepsun.kototoro.aiagent.domain.OpenCodeServerClient,
    private val mcpServer: AiMcpServer,
) : ViewModel() {

    data class UiMessage(val role: String, val text: String)

    data class PendingConfirm(
        val toolName: String,
        val argsText: String,
        val deferred: CompletableDeferred<Boolean>,
    )

    val messages = mutableStateListOf<UiMessage>()

    var input by mutableStateOf("")
        private set

    var isSending by mutableStateOf(false)
        private set

    var statusText by mutableStateOf<String?>(null)
        private set

    var pendingConfirm by mutableStateOf<PendingConfirm?>(null)
        private set

    var notice by mutableStateOf<String?>(null)

    var backendType by mutableStateOf(settings.aiBackendType)
    var serverUrl by mutableStateOf(settings.aiServerUrl)
    var serverPassword by mutableStateOf(settings.aiServerPassword)
    var serverModel by mutableStateOf(settings.aiServerModel)

    var baseUrl by mutableStateOf(settings.aiAgentApiBaseUrl)
    var apiKey by mutableStateOf(settings.aiAgentApiKey)
    var model by mutableStateOf(settings.aiAgentModel)
    var confirmActions by mutableStateOf(settings.aiAgentConfirmActions)
    var mcpEnabled by mutableStateOf(settings.aiMcpEnabled)
    var mcpPortText by mutableStateOf(settings.aiMcpPort.toString())
    var mcpToken by mutableStateOf(settings.aiMcpToken)
    var isTesting by mutableStateOf(false)
        private set

    private val history = mutableListOf<AiChatMessage>()

    fun onInputChange(value: String) {
        input = value
    }

    fun saveSettings() {
        settings.aiBackendType = backendType
        settings.aiServerUrl = serverUrl
        settings.aiServerPassword = serverPassword
        settings.aiServerModel = serverModel
        settings.aiAgentApiBaseUrl = baseUrl
        settings.aiAgentApiKey = apiKey
        settings.aiAgentModel = model
        settings.aiAgentConfirmActions = confirmActions
        mcpPortText.toIntOrNull()?.let { settings.aiMcpPort = it }
        notice = "AI settings saved"
    }

    fun testConnection() {
        if (isTesting) return
        isTesting = true
        statusText = "Testing connection…"
        viewModelScope.launch {
            try {
                if (backendType == "opencode_server") {
                    val sessions = serverClient.ping(serverUrl.trim(), serverPassword.trim())
                    notice = "Connected to OpenCode server at ${serverUrl.trim()} ($sessions existing sessions)"
                } else {
                    val models = client.listModels(baseUrl.trim(), apiKey.trim())
                    if (model.isBlank() && models.isNotEmpty()) {
                        model = models.first()
                    }
                    notice = if (models.isEmpty()) {
                        "Connected, but the endpoint returned no models. Set a model name manually."
                    } else {
                        "Connected. Models: ${models.take(12).joinToString(", ")}"
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                notice = "Connection failed: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                isTesting = false
                statusText = null
            }
        }
    }

    fun toggleMcpEnabled(enabled: Boolean) {
        mcpPortText.toIntOrNull()?.let { settings.aiMcpPort = it }
        mcpEnabled = enabled
        settings.aiMcpEnabled = enabled
        if (enabled) {
            runCatching { mcpServer.start() }.fold(
                onSuccess = { notice = "MCP server listening at ${localEndpoint()}" },
                onFailure = { error ->
                    mcpEnabled = false
                    settings.aiMcpEnabled = false
                    notice = "Could not start MCP server: ${error.message}"
                },
            )
        } else {
            mcpServer.stop()
            notice = "MCP server stopped"
        }
    }

    fun regenerateMcpToken() {
        settings.aiMcpToken = UUID.randomUUID().toString().replace("-", "")
        mcpToken = settings.aiMcpToken
        notice = "New MCP token generated"
    }

    fun localEndpoint(): String {
        val ip = localIpv4() ?: "0.0.0.0"
        return "http://$ip:${settings.aiMcpPort}/mcp"
    }

    fun send() {
        val text = input.trim()
        if (text.isEmpty() || isSending) return
        input = ""
        messages += UiMessage(role = "user", text = text)
        history += AiChatMessage(role = "user", content = text)
        viewModelScope.launch {
            isSending = true
            statusText = "Thinking…"
            try {
                val reply = runner.run(
                    history = history,
                    onStatus = { statusText = it },
                    onToolEvent = { toolName, preview ->
                        messages += UiMessage(role = "tool", text = "$toolName → ${preview.take(600)}")
                    },
                    confirm = { def: AiToolDef, args ->
                        val deferred = CompletableDeferred<Boolean>()
                        pendingConfirm = PendingConfirm(
                            toolName = def.name,
                            argsText = args.toString(),
                            deferred = deferred,
                        )
                        deferred.await()
                    },
                )
                messages += UiMessage(role = "assistant", text = reply)
            } catch (e: CancellationException) {
                // navigating away cancels the request; partial tool messages stay visible
            } catch (e: Throwable) {
                messages += UiMessage(role = "error", text = e.message ?: e.javaClass.simpleName)
            } finally {
                isSending = false
                statusText = null
            }
        }
    }

    fun answerConfirm(allowed: Boolean) {
        val pending = pendingConfirm
        pendingConfirm = null
        pending?.deferred?.complete(allowed)
    }

    fun consumeNotice() {
        notice = null
    }

    companion object {
        fun localIpv4(): String? = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                ?.hostAddress
        }.getOrNull()
    }
}
