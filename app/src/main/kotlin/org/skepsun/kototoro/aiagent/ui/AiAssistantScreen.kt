package org.skepsun.kototoro.aiagent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import org.skepsun.kototoro.R

@Composable
fun AiAssistantRoute(
    contentPadding: PaddingValues = PaddingValues(0.dp),
    viewModel: AiAssistantViewModel = hiltViewModel(),
) {
    AiAssistantScreen(viewModel = viewModel, contentPadding = contentPadding)
}

@Composable
private fun AiAssistantScreen(
    viewModel: AiAssistantViewModel,
    contentPadding: PaddingValues,
) {
    var showSettings by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    LaunchedEffect(viewModel.messages.size) {
        if (viewModel.messages.isNotEmpty()) {
            listState.animateScrollToItem(viewModel.messages.lastIndex)
        }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding)
            .imePadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.ai_agent),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = { showSettings = true }) {
                Icon(Icons.Default.Settings, contentDescription = stringResource(R.string.ai_agent_settings))
            }
        }
        HorizontalDivider()

        Box(modifier = Modifier.weight(1f)) {
            if (viewModel.messages.isEmpty()) {
                Text(
                    text = stringResource(R.string.ai_agent_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .padding(24.dp)
                        .align(Alignment.Center),
                )
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(viewModel.messages.size) { index ->
                        MessageBubble(viewModel.messages[index])
                    }
                }
            }
        }

        viewModel.statusText?.let { status ->
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Text(
                    text = status,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = viewModel.input,
                onValueChange = viewModel::onInputChange,
                modifier = Modifier.weight(1f),
                placeholder = { Text(stringResource(R.string.ai_agent_input_hint)) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { viewModel.send() }),
                maxLines = 4,
            )
            Button(
                onClick = viewModel::send,
                enabled = !viewModel.isSending && viewModel.input.isNotBlank(),
            ) {
                Text(stringResource(R.string.ai_agent_send))
            }
        }
    }

    viewModel.pendingConfirm?.let { pending ->
        AlertDialog(
            onDismissRequest = { viewModel.answerConfirm(false) },
            title = { Text(stringResource(R.string.ai_agent_confirm_title)) },
            text = {
                Column {
                    Text(pending.toolName, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(8.dp))
                    Text(pending.argsText, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.answerConfirm(true) }) {
                    Text(stringResource(R.string.ai_agent_confirm_allow))
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.answerConfirm(false) }) {
                    Text(stringResource(R.string.ai_agent_confirm_deny))
                }
            },
        )
    }

    if (showSettings) {
        AiAgentSettingsDialog(
            viewModel = viewModel,
            onDismiss = { showSettings = false },
        )
    }
}

@Composable
private fun MessageBubble(message: AiAssistantViewModel.UiMessage) {
    when (message.role) {
        "user" -> Bubble(message.text, alignEnd = true, container = MaterialTheme.colorScheme.primaryContainer)
        "tool" -> Bubble(
            text = message.text,
            alignEnd = false,
            container = MaterialTheme.colorScheme.surfaceVariant,
            expand = true,
            monospace = true,
        )
        "error" -> Bubble(message.text, alignEnd = true, container = MaterialTheme.colorScheme.errorContainer)
        else -> Bubble(message.text, alignEnd = false, container = MaterialTheme.colorScheme.surfaceVariant)
    }
}

@Composable
private fun Bubble(
    text: String,
    alignEnd: Boolean,
    container: androidx.compose.ui.graphics.Color,
    expand: Boolean = false,
    monospace: Boolean = false,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (alignEnd) Arrangement.End else Arrangement.Start,
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = container,
            modifier = Modifier
                .then(if (expand) Modifier.fillMaxWidth() else Modifier.widthIn(max = 560.dp)),
        ) {
            Text(
                text = text,
                style = if (monospace) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
                fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            )
        }
    }
}

@Composable
private fun AiAgentSettingsDialog(
    viewModel: AiAssistantViewModel,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ai_agent_settings)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = viewModel.backendType == "opencode_server",
                        onClick = { viewModel.backendType = "opencode_server" },
                        label = { Text(stringResource(R.string.ai_backend_opencode)) },
                    )
                    FilterChip(
                        selected = viewModel.backendType == "openai",
                        onClick = { viewModel.backendType = "openai" },
                        label = { Text(stringResource(R.string.ai_backend_openai)) },
                    )
                }
                if (viewModel.backendType == "opencode_server") {
                    OutlinedTextField(
                        value = viewModel.serverUrl,
                        onValueChange = { viewModel.serverUrl = it },
                        label = { Text(stringResource(R.string.ai_server_url)) },
                        supportingText = { Text(stringResource(R.string.ai_server_hint)) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = viewModel.serverPassword,
                        onValueChange = { viewModel.serverPassword = it },
                        label = { Text(stringResource(R.string.ai_server_password)) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                    )
                    OutlinedTextField(
                        value = viewModel.serverModel,
                        onValueChange = { viewModel.serverModel = it },
                        label = { Text(stringResource(R.string.ai_server_model)) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                } else {
                    OutlinedTextField(
                        value = viewModel.baseUrl,
                        onValueChange = { viewModel.baseUrl = it },
                        label = { Text(stringResource(R.string.ai_agent_endpoint_url)) },
                        supportingText = { Text(stringResource(R.string.ai_agent_endpoint_hint)) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = viewModel.apiKey,
                        onValueChange = { viewModel.apiKey = it },
                        label = { Text(stringResource(R.string.ai_agent_api_key)) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                    )
                    OutlinedTextField(
                        value = viewModel.model,
                        onValueChange = { viewModel.model = it },
                        label = { Text(stringResource(R.string.ai_agent_model)) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.ai_agent_confirm_actions), style = MaterialTheme.typography.titleSmall)
                        Text(
                            stringResource(R.string.ai_agent_confirm_actions_summary),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = viewModel.confirmActions, onCheckedChange = { viewModel.confirmActions = it })
                }
                HorizontalDivider()
                Text(
                    stringResource(R.string.ai_agent_mcp_server),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    stringResource(R.string.ai_agent_mcp_summary),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.ai_agent_mcp_endpoint),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                    Switch(checked = viewModel.mcpEnabled, onCheckedChange = viewModel::toggleMcpEnabled)
                }
                OutlinedTextField(
                    value = viewModel.mcpPortText,
                    onValueChange = { viewModel.mcpPortText = it.filter(Char::isDigit).take(5) },
                    label = { Text(stringResource(R.string.ai_agent_mcp_port)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                OutlinedTextField(
                    value = viewModel.mcpToken,
                    onValueChange = {},
                    readOnly = true,
                    label = { Text(stringResource(R.string.ai_agent_mcp_token)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    trailingIcon = {
                        TextButton(onClick = viewModel::regenerateMcpToken) {
                            Text(stringResource(R.string.ai_agent_mcp_regenerate))
                        }
                    },
                )
                val endpoint = remember(viewModel.mcpEnabled, viewModel.mcpPortText) {
                    "http://${AiAssistantViewModel.localIpv4() ?: "0.0.0.0"}:${viewModel.mcpPortText.ifBlank { "8765" }}/mcp"
                }
                Text(
                    text = stringResource(R.string.ai_agent_mcp_opencode_hint) + "\n" +
                        "{\n  \"mcp\": {\n    \"yokai\": {\n      \"type\": \"remote\",\n      \"url\": \"$endpoint\",\n" +
                        "      \"headers\": { \"Authorization\": \"Bearer ${viewModel.mcpToken}\" },\n      \"enabled\": true\n    }\n  }\n}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
                viewModel.notice?.let { notice ->
                    Text(
                        text = notice,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                viewModel.saveSettings()
                onDismiss()
            }) {
                Text(stringResource(R.string.ai_agent_save))
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = viewModel::testConnection, enabled = !viewModel.isTesting) {
                    Text(stringResource(R.string.ai_agent_test_connection))
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        },
    )
}
