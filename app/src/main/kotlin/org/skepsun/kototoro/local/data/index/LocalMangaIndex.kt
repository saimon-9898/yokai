package org.skepsun.kototoro.local.data.index

import android.content.Context
import androidx.core.net.toUri
import androidx.core.content.edit
import androidx.room.withTransaction
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.skepsun.kototoro.core.db.MangaDatabase
import org.skepsun.kototoro.core.model.isLocal
import org.skepsun.kototoro.core.parser.ContentDataRepository
import org.skepsun.kototoro.core.util.ext.printStackTraceDebug
import org.skepsun.kototoro.core.util.ext.toUriOrNull
import org.skepsun.kototoro.local.data.LocalMangaRepository
import org.skepsun.kototoro.local.data.LocalStorageManager
import org.skepsun.kototoro.local.data.input.LocalContentParser
import org.skepsun.kototoro.local.novel.LocalNovelRepository
import org.skepsun.kototoro.local.domain.model.LocalContent
import org.skepsun.kototoro.parsers.util.runCatchingCancellable
import java.io.File
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

@Singleton
class LocalContentIndex @Inject constructor(
    private val mangaDataRepository: ContentDataRepository,
    private val db: MangaDatabase,
    @ApplicationContext context: Context,
    private val localContentRepositoryProvider: Provider<LocalMangaRepository>,
    private val localNovelRepositoryProvider: Provider<LocalNovelRepository>,
    private val storageManager: LocalStorageManager,
) : FlowCollector<LocalContent?> {

private val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
private val mutex = Mutex()

private val currentVersion: Int
    get() = prefs.getInt(KEY_VERSION, 0)

override suspend fun emit(value: LocalContent?) {
    if (value != null) {
        put(value)
    }
}

suspend fun update() = mutex.withLock {
    updateIndex(readableRootKeys())
}

private suspend fun updateIndex(rootKeys: Set<String>) {
    val dao = db.getLocalContentIndexDao()
    val indexed = HashSet<Long>()
    val repairDownloadOwners = currentVersion < 8
    // Scan first, write afterwards (Kotatsu parity): the scan opens every archive in every
    // storage root and can take minutes; it must not run inside a transaction. Entries the
    // scan could not parse (transient SAF denial, a corrupt archive) keep their existing
    // index row below instead of being pruned — the previous behaviour deleted every row
    // the scan missed, emptying the Local list until the next version/roots change.
    val found = ArrayList<LocalContent>()
    localContentRepositoryProvider.get()
        .getRawListAsFlow()
        .collect { found.add(it) }
    // novels
    localNovelRepositoryProvider.get()
        .getAllLocalNovels()
        .forEach { found.add(it) }

    if (found.isEmpty()) {
        val existingRows = dao.findAllPaths()
        if (existingRows.isNotEmpty()) {
            // A scan that found nothing while the index has rows is almost certainly a
            // transient failure (revoked SAF grant, unmounted volume), not an empty
            // library. Keep the previous index and leave the version untouched so the
            // next list load retries instead of locking in the empty result.
            android.util.Log.w(
                TAG,
                "Local scan found 0 entries but index holds ${existingRows.size} rows; keeping previous index",
            )
            return
        }
    }

    // One transaction per entry: a failed write inside a nested transaction marks the outer one for
    // rollback even when caught, so a single bad entry (e.g. a foreign key violation) used to fail the
    // whole rebuild on every list load.
    for (content in found) {
        runCatchingCancellable {
            db.withTransaction {
                val id = upsert(content)
                if (repairDownloadOwners && !content.manga.isLocal) repairDownloadOwner(content, id)
                id
            }
        }.onSuccess {
            indexed.add(it)
        }.onFailure {
            android.util.Log.w(
                TAG,
                "Skipped local entry id=${content.manga.id} source=${content.manga.source.name} " +
                    "uri=${content.toUri()}: ${it.javaClass.simpleName}: ${it.message}",
            )
        }
    }
    db.withTransaction {
        for (row in dao.findAllPaths()) {
            // Prune only when the location is positively gone. A null existence result means
            // "unknown" (revoked SAF grant / provider error / unsupported scheme) and must keep
            // the row, otherwise a transient permission loss wipes the library index.
            if (row.mangaId !in indexed && localPathExists(row.path) == false) {
                dao.delete(row.mangaId)
            }
        }
    }
    // Capture roots before scanning so a concurrent directory change remains pending.
    prefs.edit {
        putInt(KEY_VERSION, VERSION)
        putStringSet(KEY_ROOTS, rootKeys)
    }
}

/**
 * Whether an indexed storage location is still there.
 *
 * Returns `null` when existence cannot be determined (a revoked SAF grant throws
 * SecurityException, the provider is unavailable, or the URI scheme is unsupported); callers
 * must treat `null` as "keep". `false` is returned only for a definitive file/provider
 * "not found", so destructive pruning never acts on an uncertain result.
 */
private fun localPathExists(path: String): Boolean? {
    val uri = path.toUriOrNull() ?: return File(path).exists()
    return when (uri.scheme) {
        null, "file" -> File(uri.path ?: path).exists()
        "content" -> try {
            com.hippo.unifile.UniFile.fromUri(
                com.github.tvbox.osc.base.App.getInstance(),
                uri,
            )?.exists()
        } catch (e: Exception) {
            null
        }

        else -> null
    }
}

    suspend fun updateIfRequired() = mutex.withLock {
        val roots = readableRootKeys()
        if (currentVersion < VERSION || prefs.getStringSet(KEY_ROOTS, null) != roots) {
            updateIndex(roots)
        }
    }

    // Import notifications also drive this index's writer. List consumers must wait for the
    // committed index change rather than racing the writer on the same notification.
    fun observeChanges(): Flow<Unit> = db.invalidationTracker
        .createFlow("local_index", emitInitialState = false)
        .map { Unit }

    suspend fun get(mangaId: Long, withDetails: Boolean): LocalContent? {
        updateIfRequired()
        return getIndexed(mangaId, withDetails, waitForPendingUpdate = true)
    }

    /** Resolve an indexed root without starting a library scan or rewriting the index. */
    internal suspend fun getIndexed(
        mangaId: Long,
        withDetails: Boolean,
        waitForPendingUpdate: Boolean = false,
    ): LocalContent? {
        val dao = db.getLocalContentIndexDao()
        val path = dao.findPath(mangaId)
            ?: (if (waitForPendingUpdate && mutex.isLocked) mutex.withLock { dao.findPath(mangaId) } else null)
            ?: return null
        return runCatchingCancellable {
            val uri = path.toUri()
            if (uri.scheme == null) {
                val dir = File(path)
                val novel = localNovelRepositoryProvider.get().getLocalNovel(dir, withDetails)
                if (novel != null) return@runCatchingCancellable novel
                LocalContentParser(dir).getContent(withDetails)
            } else {
                // A downloaded folder keeps the remote url in its manga, so the indexed path is the location.
                (localContentRepositoryProvider.get().getLinkedVideoDirectoryContent(uri, withDetails)
                    ?: LocalContentParser(uri).getContent(withDetails)).copy(storageUri = uri)
            }
        }.onFailure {
            it.printStackTraceDebug()
        }.getOrNull()?.let { content ->
            if (content.manga.id == mangaId) content else content.copy(manga = content.manga.copy(id = mangaId))
        }
    }

    suspend operator fun contains(mangaId: Long): Boolean {
        return db.getLocalContentIndexDao().findPath(mangaId) != null
    }

    suspend fun put(manga: LocalContent) = mutex.withLock {
        db.withTransaction {
            upsert(manga)
        }
    }

    suspend fun delete(mangaId: Long) = mutex.withLock {
        db.getLocalContentIndexDao().delete(mangaId)
    }

    suspend fun getAvailableTags(skipNsfw: Boolean): List<String> {
        val dao = db.getLocalContentIndexDao()
        return if (skipNsfw) {
            dao.findTags(isNsfw = false)
        } else {
            dao.findTags()
        }
    }

    private suspend fun upsert(manga: LocalContent): Long {
        // Local chapter URLs describe payloads on disk. Keep them out of the remote catalog.
        val stored = mangaDataRepository.storeContentAndReturn(
            manga.manga.copy(chapters = null),
            replaceExisting = true,
        )
        db.getLocalContentIndexDao().upsert(
            LocalContentIndexEntity(
                mangaId = stored.id,
                path = manga.toUri().toString(),
            ),
        )
        return stored.id
    }

    /** Old SAF scans stored the document URI in both remote URL fields. */
    private suspend fun repairDownloadOwner(content: LocalContent, ownerId: Long) {
        val path = content.toUri().toString()
        val old = db.getMangaDao().findBySourceAndUrl(content.manga.source.name, path)?.manga ?: return
        if (old.id == ownerId || old.publicUrl != path || old.title != content.manga.title ||
            db.getLocalContentIndexDao().findPath(old.id) != path
        ) return

        val history = db.getHistoryDao()
        history.find(old.id)?.let { previous ->
            val current = history.findIncludingDeleted(ownerId)
            if (current == null || previous.updatedAt > current.updatedAt) {
                history.upsertSync(previous.copy(mangaId = ownerId))
            }
            history.delete(old.id)
        }
        db.getScrobblingDao().moveDownloadBindings(old.id, ownerId)
        db.getTrackingSiteDao().moveDownloadLinks(old.id, ownerId)
    }

    private fun LocalContent.toEntity() = LocalContentIndexEntity(
        mangaId = manga.id,
        path = toUri().toString(),
    )

    private suspend fun readableRootKeys(): Set<String> {
        val linkedVideoDirs = storageManager.linkedVideoDirectoryUris
        return buildSet {
            for (root in storageManager.getAllReadableRoots()) {
                add(root.key)
                if (root.uri in linkedVideoDirs) add("linked-video:${root.key}")
            }
        }
    }

    companion object {

        private const val TAG = "LocalContentIndex"
        private const val PREF_NAME = "_local_index"
        private const val KEY_VERSION = "ver"
        private const val KEY_ROOTS = "readable_roots"
        private const val VERSION = 8
    }
}
