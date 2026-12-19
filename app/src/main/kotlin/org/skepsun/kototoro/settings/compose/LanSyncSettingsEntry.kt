package org.skepsun.kototoro.settings.compose

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleEventEffect
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import org.skepsun.kototoro.R
import org.skepsun.kototoro.core.db.MangaDatabase
import org.skepsun.kototoro.core.library.AndroidLanPairingSettingsSession
import org.skepsun.kototoro.core.library.AndroidLanSyncSettingsSession
import org.skepsun.kototoro.core.library.LanProgressImportResult
import org.skepsun.kototoro.core.library.LibraryLanProgressSync
import org.skepsun.kototoro.core.library.NearbySyncUnavailable
import org.skepsun.kototoro.core.model.isLocal
import org.skepsun.kototoro.core.network.LocalNetworkPermissionHelper
import org.skepsun.kototoro.core.parser.ContentRepositoryFactory
import org.skepsun.kototoro.core.parser.ParserContentRepository
import org.skepsun.kototoro.core.parser.kotatsu.KotatsuParserRepository
import org.skepsun.kototoro.explore.data.ContentSourcesRepository
import org.skepsun.kototoro.extensions.runtime.tachiyomi.TachiyomiXSourceAdapter
import org.skepsun.kototoro.local.data.LocalContentShareServer
import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.sync.lan.LanFileManifest
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL

private suspend fun loadPhoneManifestTitles(manifest: LanFileManifest): List<String> = withContext(Dispatchers.IO) {
    runCatching {
        val url = URL("http://${manifest.host}:${manifest.port}/v1/manifest?token=${manifest.token}")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 3000
            readTimeout = 5000
        }
        conn.inputStream.bufferedReader().use { reader ->
            val arr = JSONArray(reader.readText())
            (0 until minOf(arr.length(), 50)).map { i -> arr.getJSONObject(i).optString("title") }
        }
    }.getOrDefault(emptyList())
}

@HiltViewModel
internal class LanSyncSettingsViewModel @Inject constructor(
    private val database: MangaDatabase,
    private val sources: ContentSourcesRepository,
    private val factory: ContentRepositoryFactory,
    private val localShareServer: LocalContentShareServer,
) : ViewModel() {
    suspend fun open(context: Context): AndroidLanSyncSettingsSession {
        // Reuse the local catalog snapshot refreshed by the transport immediately before apply.
        // Re-enumerating all extensions once per sender-provided name is prohibitively expensive.
        var enabled = emptyMap<String, List<ContentSource>>()
        val library = LibraryLanProgressSync(database) { name ->
            val source = enabled[name]?.singleOrNull() ?: return@LibraryLanProgressSync null
            if (source is TachiyomiXSourceAdapter) {
                source.baseUrlOrNull
            } else {
                val repository = factory.create(source)
                if (repository.source.name != name) return@LibraryLanProgressSync null
                when (repository) {
                    is ParserContentRepository -> "https://${repository.domain}"
                    is KotatsuParserRepository -> "https://${repository.domain}"
                    else -> null
                }
            }
        }
        withContext(Dispatchers.IO) { runCatching { localShareServer.ensureStarted() } }
        return AndroidLanSyncSettingsSession.open(
            context = context,
            library = library,
            enabledOnlineSources = {
                enabled = sources.getEnabledSources().filterNot { it.isLocal }.groupBy { it.name }
                enabled.keys
            },
            localManifest = {
                runCatching {
                    val port = localShareServer.ensureStarted()
                    val endpoint = localShareServer.endpoint() ?: return@runCatching null
                    LanFileManifest(
                        deviceName = Build.MODEL ?: "Kototoro",
                        host = endpoint.first,
                        port = port,
                        token = localShareServer.currentToken,
                    )
                }.getOrNull()
            },
        )
    }
}

@Composable
internal fun LanSyncSettingsEntry() {
    var opened by remember { mutableStateOf(false) }
    Button(onClick = { opened = true }) { Text(stringResource(R.string.lan_sync_devices)) }
    if (opened) LanSyncDialog(onClose = { opened = false })
}

private enum class SyncAction { Wait, Find, Connect, Forget }

@Composable
private fun LanSyncDialog(onClose: () -> Unit, viewModel: LanSyncSettingsViewModel = hiltViewModel()) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var granted by remember { mutableStateOf(LocalNetworkPermissionHelper.isGranted(context)) }
    val askPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = LocalNetworkPermissionHelper.isGranted(context)
    }
    var session by remember { mutableStateOf<AndroidLanSyncSettingsSession?>(null) }
    var peers by remember { mutableStateOf(emptyList<AndroidLanSyncSettingsSession.Peer>()) }
    var selected by remember { mutableStateOf<AndroidLanSyncSettingsSession.Peer?>(null) }
    var action by remember { mutableStateOf<SyncAction?>(null) }
    var includeWorks by remember(selected) { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var loading by remember { mutableStateOf(true) }
    var address by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("") }
    var listening by remember { mutableStateOf<Pair<String, Int>?>(null) }
    var report by remember { mutableStateOf<LanProgressImportResult?>(null) }
    var message by remember { mutableStateOf<Int?>(null) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        granted = LocalNetworkPermissionHelper.isGranted(context)
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { job?.cancel(); onClose() }
    LaunchedEffect(Unit) {
        try {
            val opened = viewModel.open(context)
            peers = opened.peers()
            session = opened
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            message = R.string.lan_sync_failed
        } finally {
            loading = false
        }
    }
    fun runStep(needsNetwork: Boolean, block: suspend () -> Unit) {
        if (job != null || (needsNetwork && !LocalNetworkPermissionHelper.isGranted(context))) return
        report = null
        message = null
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                block()
            } catch (_: NearbySyncUnavailable) {
                message = R.string.lan_sync_no_match
            } catch (_: TimeoutCancellationException) {
                message = R.string.lan_sync_failed
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                message = R.string.lan_sync_failed
            } finally {
                listening = null
                job = null
            }
        }
        job?.start()
    }
    fun completed(result: LanProgressImportResult?) {
        if (result == null) message = R.string.lan_pairing_one_network else report = result
        action = null
    }

    val canDiscover = AndroidLanPairingSettingsSession.canDiscover
    val isTv = remember(context) { context.packageManager.hasSystemFeature("android.software.leanback") }
    val focus = remember { FocusRequester() }
    val first = if (isTv) Modifier.focusRequester(focus) else Modifier
    Dialog(onDismissRequest = onClose, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(color = MaterialTheme.colorScheme.surface, shape = MaterialTheme.shapes.large) {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val active = session
                val peer = selected
                val busy = job != null
                val focusClose = loading || busy || active == null || (peer == null && peers.isEmpty())
                if (isTv) {
                    LaunchedEffect(loading, active, peer, action, busy, granted, peers.size) { focus.requestFocus() }
                }
                Text(stringResource(R.string.lan_sync_devices), style = MaterialTheme.typography.titleLarge)
                Text(
                    stringResource(R.string.lan_sync_drive_notice),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (active != null) Text(stringResource(R.string.lan_sync_this_device, active.localLabel))
                if (peer != null && !busy && action != SyncAction.Forget) {
                    Row(
                        modifier = Modifier.fillMaxWidth().toggleable(includeWorks, role = Role.Checkbox) { includeWorks = it },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = includeWorks, onCheckedChange = null)
                        Text(stringResource(R.string.lan_sync_with_works))
                    }
                    Text(stringResource(R.string.lan_sync_works_hint), style = MaterialTheme.typography.bodySmall)
                }
                report?.let {
                    Text(stringResource(R.string.lan_sync_summary, it.changed, it.unchanged, it.addedWorks))
                    if (it.skipped > 0) {
                        Text(stringResource(R.string.lan_sync_unmatched, it.missingWork, it.unavailableSource, it.ambiguousWork))
                    }
                    if (it.categoriesChanged > 0 || it.favouritesChanged > 0 || it.bookmarksChanged > 0) {
                        Text("Library: ${it.categoriesChanged} categories, ${it.favouritesChanged} favourites, ${it.bookmarksChanged} bookmarks")
                    }
                    if (it.manifestReceived) {
                        Text("Phone storage link received. Open Local storage to browse phone downloads.")
                    }
                }
                message?.let { Text(stringResource(it)) }
                when {
                    loading -> Text(stringResource(R.string.lan_sync_loading))
                    busy -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(stringResource(if (action == SyncAction.Find) R.string.lan_sync_finding else R.string.lan_sync_wait))
                        listening?.let { endpoint ->
                            Text(stringResource(if (canDiscover) R.string.lan_sync_incoming else R.string.lan_sync_other_device))
                            Text(stringResource(R.string.lan_sync_endpoint, endpoint.first, endpoint.second),
                                style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    active == null -> Unit
                    peer == null -> if (peers.isEmpty()) {
                        Text(stringResource(R.string.lan_sync_no_devices))
                    } else {
                        Text(stringResource(R.string.lan_pairing_trust), style = MaterialTheme.typography.bodySmall)
                        peers.forEachIndexed { index, item ->
                            Button(onClick = {
                                selected = item
                                report = null
                                message = null
                            }, modifier = (if (index == 0) first else Modifier).fillMaxWidth()) {
                                Text(stringResource(R.string.lan_sync_peer, item.label))
                            }
                        }
                    }
                    action == SyncAction.Forget -> {
                        Text(stringResource(R.string.lan_sync_forget_prompt, peer.label))
                        Button(modifier = first, onClick = { action = null }) {
                            Text(stringResource(android.R.string.cancel))
                        }
                        Button(onClick = {
                            runStep(needsNetwork = false) {
                                active.forget(peer)
                                selected = null
                                action = null
                                peers = active.peers()
                            }
                        }) { Text(stringResource(R.string.lan_sync_forget)) }
                    }
                    !granted -> {
                        Button(modifier = first, onClick = {
                            askPermission.launch(LocalNetworkPermissionHelper.PERMISSION)
                        }) { Text(stringResource(R.string.lan_pairing_allow_network)) }
                        Button(onClick = {
                            context.startActivity(LocalNetworkPermissionHelper.createAppSettingsIntent(context))
                        }) { Text(stringResource(R.string.settings)) }
                    }
                    action == SyncAction.Connect -> {
                        OutlinedTextField(
                            address, { address = it.take(15) }, modifier = first, singleLine = true,
                            label = { Text(stringResource(R.string.lan_pairing_ipv4)) },
                        )
                        OutlinedTextField(
                            port, { port = it.filter { c -> c in '0'..'9' }.take(5) }, singleLine = true,
                            label = { Text(stringResource(R.string.lan_pairing_port)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        )
                        val validPort = port.toIntOrNull()?.takeIf { it in 1..65535 }
                        Button(enabled = address.isNotBlank() && validPort != null, onClick = {
                            val host = address
                            if (validPort != null) runStep(needsNetwork = true) { completed(active.connectFull(peer, host, validPort)) }
                        }) { Text(stringResource(R.string.lan_sync_connect_now)) }
                    }
                    else -> {
                        Text(stringResource(R.string.lan_sync_peer, peer.label), style = MaterialTheme.typography.titleMedium)
                        val manifest = remember(peer, report) { session?.loadManifest(peer) }
                        if (manifest != null) {
                            Text("Phone downloads linked: ${manifest.deviceName} (${manifest.host}:${manifest.port})", style = MaterialTheme.typography.bodySmall)
                            var phoneItems by remember(manifest) { mutableStateOf<List<String>>(emptyList()) }
                            LaunchedEffect(manifest) { phoneItems = loadPhoneManifestTitles(manifest) }
                            if (phoneItems.isNotEmpty()) {
                                Text("Phone local storage (${phoneItems.size} shown):", style = MaterialTheme.typography.bodyMedium)
                                phoneItems.take(20).forEach { title ->
                                    Text("• $title", style = MaterialTheme.typography.bodySmall)
                                }
                                Text("Content streams from phone over Wi-Fi when opened on linked device.", style = MaterialTheme.typography.bodySmall)
                            } else {
                                Text("Sync while both devices are on the same Wi-Fi to load phone downloads.", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        if (canDiscover) {
                            Text(stringResource(R.string.lan_sync_steps), style = MaterialTheme.typography.bodyMedium)
                            Button(modifier = first.fillMaxWidth(), onClick = {
                                action = SyncAction.Find
                                runStep(needsNetwork = true) { completed(active.findAndConnectFull(peer)) }
                            }) { Text(stringResource(R.string.lan_sync_find)) }
                        }
                        OutlinedButton(modifier = (if (canDiscover) Modifier else first).fillMaxWidth(), onClick = {
                            action = SyncAction.Wait
                            runStep(needsNetwork = true) {
                                completed(active.listenFull(peer) { host, port -> listening = host to port })
                            }
                        }) { Text(stringResource(if (canDiscover) R.string.lan_sync_ready else R.string.lan_sync_listen)) }
                        TextButton(onClick = { action = SyncAction.Connect }) {
                            Text(stringResource(R.string.lan_sync_enter_endpoint))
                        }
                    }
                }
                if (!busy && peer != null && action != SyncAction.Forget) {
                    TextButton(onClick = { action = SyncAction.Forget }) { Text(stringResource(R.string.lan_sync_forget)) }
                    TextButton(onClick = { selected = null; action = null; address = ""; port = "" }) {
                        Text(stringResource(R.string.lan_sync_choose_another))
                    }
                }
                TextButton(modifier = if (focusClose) first else Modifier, onClick = onClose) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        }
    }
}
