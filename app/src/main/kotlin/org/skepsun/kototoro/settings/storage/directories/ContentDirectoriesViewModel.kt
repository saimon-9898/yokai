package org.skepsun.kototoro.settings.storage.directories

import android.content.Context
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.skepsun.kototoro.core.prefs.AppSettings
import org.skepsun.kototoro.core.ui.BaseViewModel
import org.skepsun.kototoro.local.data.LocalStorageManager
import org.skepsun.kototoro.local.data.LocalStorageRoot
import org.skepsun.kototoro.local.data.StorageContentKind
import org.skepsun.kototoro.local.domain.model.computeTreeSize
import javax.inject.Inject

@HiltViewModel
class ContentDirectoriesViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val storageManager: LocalStorageManager,
    private val settings: AppSettings,
) : BaseViewModel() {

    val mangaItems = MutableStateFlow(emptyList<DirectoryConfigModel>())
    val novelItems = MutableStateFlow(emptyList<DirectoryConfigModel>())
    val videoItems = MutableStateFlow(emptyList<DirectoryConfigModel>())
    private val _isInitialLoading = MutableStateFlow(true)
    val isInitialLoading = _isInitialLoading.asStateFlow()
    private var loadingJob: Job? = null

    init {
        loadList()
    }

    fun updateList() {
        loadList()
    }

    fun onCustomDirectoryPicked(uri: Uri, kind: StorageContentKind) {
        launchLoadingJob(Dispatchers.Default) {
            loadingJob?.cancelAndJoin()
            storageManager.takePermissions(uri)
            val root = storageManager.resolveRoot(uri)
            if (!root.isReadable()) {
                throw AccessDeniedException(java.io.File(root.displayPath))
            }
            when (kind) {
                StorageContentKind.MANGA -> settings.userSpecifiedContentDirectoryUris += root.uri
                StorageContentKind.NOVEL -> settings.userSpecifiedNovelDirectoryUris += root.uri
                StorageContentKind.VIDEO -> settings.userSpecifiedVideoDirectoryUris += root.uri
            }
            storageManager.setDirIsNoMedia(root)
            loadList()
        }
    }

    fun onRemoveClick(root: LocalStorageRoot, kind: StorageContentKind) {
        launchLoadingJob(Dispatchers.IO) {
            when (kind) {
                StorageContentKind.MANGA -> {
                    settings.userSpecifiedContentDirectoryUris -= root.uri
                    if (settings.mangaStorageUri == root.uri) settings.mangaStorageUri = null
                }
                StorageContentKind.NOVEL -> {
                    settings.userSpecifiedNovelDirectoryUris -= root.uri
                    if (settings.novelStorageUri == root.uri) settings.novelStorageUri = null
                }
                StorageContentKind.VIDEO -> {
                    settings.userSpecifiedVideoDirectoryUris -= root.uri
                    if (settings.videoStorageUri == root.uri) settings.videoStorageUri = null
                }
            }
            storageManager.clearUnusedLocalArchiveCache()
            loadList()
        }
    }

    fun onDefaultClick(root: LocalStorageRoot, kind: StorageContentKind) {
        launchLoadingJob(Dispatchers.Default) {
            require(root.isWriteable()) { "Directory is not writeable: ${root.displayPath}" }
            when (kind) {
                StorageContentKind.MANGA -> settings.mangaStorageUri = root.uri
                StorageContentKind.NOVEL -> settings.novelStorageUri = root.uri
                StorageContentKind.VIDEO -> settings.videoStorageUri = root.uri
            }
            loadList()
        }
    }

    private fun loadList() {
        val prevJob = loadingJob
        loadingJob = launchLoadingJob(Dispatchers.Default) {
            try {
                prevJob?.cancelAndJoin()
                // Emit rows first with cached sizes: walking a whole SAF tree to compute
                // sizes blocks the list for minutes on large libraries and restarts from zero
                // on every visit. Sizes are refreshed in the background afterwards, kind by
                // kind, and persisted so reopening this screen is instant.
                val manga = loadItems(StorageContentKind.MANGA)
                val novel = loadItems(StorageContentKind.NOVEL)
                val video = loadItems(StorageContentKind.VIDEO)
                mangaItems.value = manga
                novelItems.value = novel
                videoItems.value = video
                _isInitialLoading.value = false
                mangaItems.value = withComputedSizes(manga)
                novelItems.value = withComputedSizes(novel)
                videoItems.value = withComputedSizes(video)
            } finally {
                _isInitialLoading.value = false
            }
        }
    }

    private suspend fun LocalStorageRoot.toDirectoryModelSafe(
        downloadRoot: LocalStorageRoot?,
        isAppPrivate: Boolean,
    ): DirectoryConfigModel? = try {
        DirectoryConfigModel(
            title = storageManager.getDirectoryDisplayName(this, isFullPath = false),
            root = this,
            isDefault = this == downloadRoot,
            isAccessible = isReadable() && isWriteable(),
            isAppPrivate = isAppPrivate,
            size = cachedSize(this),
            available = storageManager.computeAvailableSize(this),
        )
    } catch (_: Exception) {
        null
    }

    private suspend fun loadItems(kind: StorageContentKind): List<DirectoryConfigModel> {
        val downloadRoot = when (kind) {
            StorageContentKind.MANGA -> storageManager.getDefaultWriteableRoot()
            StorageContentKind.NOVEL -> storageManager.getDefaultNovelWriteableRoot()
            StorageContentKind.VIDEO -> storageManager.getDefaultVideoWriteableRoot()
        }
        return storageManager.getReadableRoots(kind).mapNotNull { root ->
            root.toDirectoryModelSafe(
                downloadRoot = downloadRoot,
                isAppPrivate = root.rawFile?.absolutePath?.contains(context.packageName) == true,
            )
        }
    }

    private fun withComputedSizes(items: List<DirectoryConfigModel>): List<DirectoryConfigModel> {
        val docIds = items.associate { it.root to documentIdOf(it.root.uri) }
        return items.map { item ->
            val ownId = docIds[item.root]
            val isAncestorOfAnother = ownId != null && items.any { other ->
                other != item && docIds[other.root]?.startsWith("$ownId/") == true
            }
            if (isAncestorOfAnother || isCacheFresh(item.root)) {
                item
            } else {
                runCatching {
                    val size = item.root.computeSize()
                    saveCachedSize(item.root, size)
                    item.copy(size = size)
                }.getOrDefault(item)
            }
        }
    }

    private fun LocalStorageRoot.computeSize(): Long {
        return file.computeTreeSize()
    }

    private val sizePrefs by lazy {
        context.getSharedPreferences(PREFS_DIRECTORY_SIZES, Context.MODE_PRIVATE)
    }

    private fun cachedSize(root: LocalStorageRoot): Long =
        if (sizePrefs.getLong(root.key + TS_SUFFIX, 0L) > 0L) sizePrefs.getLong(root.key, 0L) else 0L

    private fun isCacheFresh(root: LocalStorageRoot): Boolean {
        val cachedAt = sizePrefs.getLong(root.key + TS_SUFFIX, 0L)
        return cachedAt > 0L && System.currentTimeMillis() - cachedAt < SIZE_CACHE_TTL_MS
    }

    private fun saveCachedSize(root: LocalStorageRoot, size: Long) {
        sizePrefs.edit()
            .putLong(root.key, size)
            .putLong(root.key + TS_SUFFIX, System.currentTimeMillis())
            .apply()
    }

    private fun documentIdOf(uri: Uri): String? = runCatching {
        if (android.provider.DocumentsContract.isTreeUri(uri)) {
            android.provider.DocumentsContract.getTreeDocumentId(uri)
        } else {
            android.provider.DocumentsContract.getDocumentId(uri)
        }
    }.getOrNull()

    private companion object {
        const val PREFS_DIRECTORY_SIZES = "directory_sizes"
        const val TS_SUFFIX = "\u0000ts"
        const val SIZE_CACHE_TTL_MS = 7L * 24 * 60 * 60 * 1000
    }
}
