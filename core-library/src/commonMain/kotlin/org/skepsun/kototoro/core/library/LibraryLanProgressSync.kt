package org.skepsun.kototoro.core.library

import androidx.room.deferredTransaction
import androidx.room.immediateTransaction
import androidx.room.useReaderConnection
import androidx.room.useWriterConnection
import kotlinx.coroutines.CancellationException
import org.skepsun.kototoro.core.db.MangaDatabase
import org.skepsun.kototoro.history.domain.HistorySyncReconciler
import org.skepsun.kototoro.sync.google.data.model.SyncHistory
import org.skepsun.kototoro.sync.lan.AuthenticatedLanProgressChannel
import org.skepsun.kototoro.sync.lan.LanProgressBatch
import org.skepsun.kototoro.sync.lan.LanProgressCodec
import org.skepsun.kototoro.sync.lan.LanProgressEntry
import org.skepsun.kototoro.sync.lan.LanProgressExchange
import org.skepsun.kototoro.sync.lan.LanBookmarkEntry
import org.skepsun.kototoro.sync.lan.LanCategoryEntry
import org.skepsun.kototoro.sync.lan.LanFavouriteEntry
import org.skepsun.kototoro.sync.lan.LanFileManifest
import org.skepsun.kototoro.sync.lan.LanLibraryBatch
import org.skepsun.kototoro.sync.lan.LanLibraryCodec
import org.skepsun.kototoro.sync.lan.LanSyncExchange
import org.skepsun.kototoro.bookmarks.data.BookmarkEntity
import org.skepsun.kototoro.favourites.data.FavouriteCategoryEntity
import org.skepsun.kototoro.favourites.data.FavouriteEntity

/** Caller owns the write transaction, shared by the LAN and Drive apply paths. */
suspend fun MangaDatabase.applySyncedHistory(localWorkId: Long, received: SyncHistory): Boolean {
    val dao = getHistoryDao()
    val current = dao.findIncludingDeleted(localWorkId)?.let(::SyncHistory)
    val next = HistorySyncReconciler.incomingMutation(localWorkId, current, received) ?: return false
    dao.upsertSync(next.toEntity())
    return true
}

data class LanProgressImportResult(
    val changed: Int,
    val unchanged: Int = 0,
    val unavailableSource: Int = 0,
    val missingWork: Int = 0,
    val ambiguousWork: Int = 0,
    val addedWorks: Int = 0,
    val categoriesChanged: Int = 0,
    val favouritesChanged: Int = 0,
    val bookmarksChanged: Int = 0,
    val manifestReceived: Boolean = false,
) {
    val skipped: Int get() = unavailableSource + missingWork + ambiguousWork
}

/**
 * Shared database adapter. The app supplies a snapshot of configured online source IDs; a LAN
 * message can never register a source or open a work. Creation requires explicit opt-in. Only call from a trusted peer
 * session. SQLite transactions are never held during network I/O.
 */
class LibraryLanProgressSync private constructor(
    private val database: MangaDatabase,
    private val declaredHomepage: suspend (String) -> String?,
    private val includeWorks: Boolean,
) {
    constructor(
        database: MangaDatabase,
        declaredHomepage: suspend (String) -> String? = { null },
    ) : this(database, declaredHomepage, false)

    /** Scope the selection to this operation, not to the device or a persistent pairing grant. */
    fun forExchange(syncMissingWorks: Boolean) =
        LibraryLanProgressSync(database, declaredHomepage, syncMissingWorks)

    suspend fun exchange(
        channel: AuthenticatedLanProgressChannel,
        initiator: Boolean,
        export: suspend () -> List<ByteArray>,
        apply: suspend (List<ByteArray>) -> Unit,
    ) = if (includeWorks) {
        LanProgressExchange.exchangeIncludingWorks(channel, initiator, export, apply)
    } else {
        LanProgressExchange.exchange(channel, initiator, export, apply)
    }

    suspend fun exchangeFull(
        channel: AuthenticatedLanProgressChannel,
        initiator: Boolean,
        manifestProvider: suspend () -> LanFileManifest?,
        onManifest: suspend (LanFileManifest) -> Unit,
        exportProgress: suspend () -> List<ByteArray>,
        applyProgress: suspend (List<ByteArray>) -> Unit,
        exportLibrary: suspend () -> List<ByteArray>,
        applyLibrary: suspend (List<ByteArray>) -> Unit,
    ) = LanSyncExchange.exchange(
        channel = channel,
        initiator = initiator,
        manifestProvider = manifestProvider,
        onManifest = onManifest,
        exportProgress = exportProgress,
        applyProgress = applyProgress,
        exportLibrary = exportLibrary,
        applyLibrary = applyLibrary,
    )

    suspend fun exportLibraryBatches(configuredOnlineSources: Set<String>): List<ByteArray> {
        val (categories, favourites, bookmarks) = database.useReaderConnection { connection -> connection.deferredTransaction {
            val cats = database.getFavouriteCategoriesDao().dump()
            val favs = database.getFavouritesDao().findAllEntriesIncludingDeleted()
            val bmPairs = database.getBookmarksDao().findAll(0, 100_000)
            val mangaIds = (favs.map { it.mangaId } + bmPairs.values.flatten().map { it.mangaId }).distinct()
            val works = database.getMangaDao().findEntitiesByIds(mangaIds).associateBy { it.id }
            Triple(cats, favs to works, bmPairs)
        } }
        val catEntries = categories.map {
            LanCategoryEntry(
                name = it.title,
                sortKey = it.sortKey,
                order = it.order,
                track = it.track,
                showInLibrary = it.isVisibleInLibrary,
                createdAt = it.createdAt,
                deletedAt = it.deletedAt,
            )
        }
        val catNameById = categories.associate { it.categoryId.toLong() to it.title }
        val (favList, worksById) = favourites
        val favEntries = favList.mapNotNull { fav ->
            val work = worksById[fav.mangaId] ?: return@mapNotNull null
            if (work.source !in configuredOnlineSources || !LanProgressCodec.isSupportedIdentity(work.source, work.publicUrl)) return@mapNotNull null
            val catName = catNameById[fav.categoryId] ?: return@mapNotNull null
            LanFavouriteEntry(
                source = work.source,
                publicUrl = work.publicUrl,
                categoryName = catName,
                sortKey = fav.sortKey,
                pinned = fav.isPinned,
                createdAt = fav.createdAt,
                deletedAt = fav.deletedAt,
                updatedAt = fav.updatedAt,
                folder = fav.folder,
                work = if (includeWorks) LanWorkImport.metadata(work) else null,
            )
        }.distinctBy { Triple(it.source, it.publicUrl, it.categoryName) }
        val bmEntries = bookmarks.flatMap { (manga, bms) ->
            val work = worksById[manga.manga.id] ?: return@flatMap emptyList()
            if (work.source !in configuredOnlineSources || !LanProgressCodec.isSupportedIdentity(work.source, work.publicUrl)) return@flatMap emptyList()
            bms.map { bm ->
                LanBookmarkEntry(
                    source = work.source,
                    publicUrl = work.publicUrl,
                    chapterId = bm.chapterId,
                    pageId = bm.pageId,
                    page = bm.page,
                    scroll = bm.scroll,
                    imageUrl = bm.imageUrl,
                    createdAt = bm.createdAt,
                    percent = bm.percent,
                    work = if (includeWorks) LanWorkImport.metadata(work) else null,
                )
            }
        }.distinctBy { it.publicUrl to it.pageId }
        // Chunked export: each batch must stay under LanLibraryCodec.MAX_BYTES; oversized
        // groups are split recursively so large libraries never abort the whole exchange.
        val out = ArrayList<ByteArray>()
        fun encodeChunk(cats: List<LanCategoryEntry>, favs: List<LanFavouriteEntry>, bms: List<LanBookmarkEntry>) {
            val batch = LanLibraryBatch(LanLibraryBatch.CURRENT_VERSION, cats, favs, bms)
            try {
                out += LanLibraryCodec.encode(batch, includeWorks)
            } catch (e: IllegalArgumentException) {
                val total = favs.size + bms.size
                if (total <= 1) throw e
                if (favs.size >= bms.size && favs.size > 1) {
                    val half = favs.size / 2
                    encodeChunk(cats, favs.subList(0, half), bms)
                    encodeChunk(emptyList(), favs.subList(half, favs.size), emptyList())
                } else {
                    val half = bms.size / 2
                    encodeChunk(cats, favs, bms.subList(0, half))
                    encodeChunk(emptyList(), emptyList(), bms.subList(half, bms.size))
                }
            }
        }
        val favChunks = favEntries.chunked(100)
        val bmChunks = bmEntries.chunked(100)
        val pairs = maxOf(favChunks.size, bmChunks.size)
        if (pairs == 0) {
            encodeChunk(catEntries, emptyList(), emptyList())
        } else {
            for (i in 0 until pairs) {
                encodeChunk(
                    if (i == 0) catEntries else emptyList(),
                    favChunks.getOrElse(i) { emptyList() },
                    bmChunks.getOrElse(i) { emptyList() },
                )
            }
        }
        return out
    }

    suspend fun importLibraryBatches(payloads: List<ByteArray>, configuredOnlineSources: Set<String>): LanProgressImportResult {
        if (payloads.isEmpty()) return LanProgressImportResult(changed = 0)
        val batches = payloads.map { LanLibraryCodec.decode(it, includeWorks) }
        val categories = batches.flatMap { it.categories }.distinctBy { it.name }
        val favourites = batches.flatMap { it.favourites }
        val bookmarks = batches.flatMap { it.bookmarks }
        val homes = (favourites.map { it.source to it.work } + bookmarks.map { it.source to it.work })
            .asSequence()
            .filter { it.second != null && it.first in configuredOnlineSources }
            .map { it.first }.distinct().toList().associateWith { source ->
                try { declaredHomepage(source) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            }
        return database.useWriterConnection { connection -> connection.immediateTransaction {
            var categoriesChanged = 0
            var favouritesChanged = 0
            var bookmarksChanged = 0
            var addedWorks = 0
            val catDao = database.getFavouriteCategoriesDao()
            val existingCats = catDao.dump().associateBy { it.title }
            val catIdByName = mutableMapOf<String, Long>()
            for (cat in categories) {
                val local = existingCats[cat.name]
                if (local == null) {
                    if (cat.deletedAt != 0L) continue
                    val id = catDao.insert(
                        FavouriteCategoryEntity(
                            categoryId = 0,
                            createdAt = cat.createdAt,
                            sortKey = cat.sortKey,
                            title = cat.name,
                            order = cat.order ?: "NEWEST",
                            track = cat.track,
                            isVisibleInLibrary = cat.showInLibrary,
                            deletedAt = 0L,
                        )
                    )
                    catIdByName[cat.name] = id
                    categoriesChanged++
                } else {
                    catIdByName[cat.name] = local.categoryId.toLong()
                    // apply deletion if remote is newer
                    if (cat.deletedAt != 0L && local.deletedAt == 0L) {
                        catDao.delete(local.categoryId.toLong())
                        categoriesChanged++
                    }
                }
            }
            // ensure existing names mapped
            for ((name, entity) in existingCats) catIdByName.putIfAbsent(name, entity.categoryId.toLong())

            val mangaDao = database.getMangaDao()
            val allEntriesForResolve = (favourites.map { it.source to it.publicUrl } + bookmarks.map { it.source to it.publicUrl }).distinct()
            val identities = allEntriesForResolve.map { it.second }.distinct().chunked(500).flatMap { mangaDao.findLanIdentities(it) }
                .groupBy({ it.source to it.publicUrl }, { it.id })
            var nextId = minOf(mangaDao.findMinId() ?: 0L, 0L)
            val occupied = mangaDao.findLanInternalUrls(allEntriesForResolve.map { it.second }.distinct())
                .mapTo(hashSetOf()) { it.source to it.url }

            suspend fun resolveMangaId(source: String, publicUrl: String, work: org.skepsun.kototoro.sync.lan.LanWork?): Long? {
                val ids = identities[source to publicUrl]
                if (ids != null) return if (ids.size == 1) ids.single() else null
                if (work == null) return null
                val fakeEntry = LanProgressEntry(source, publicUrl, SyncHistory(0L, 0L, 0L, 0L, 0, 0f, 0f, 0), work)
                val candidate = LanWorkImport.candidate(fakeEntry.copy(progress = SyncHistory(0L, 1L, 0L, 1L, 1, 0f, 0f, 1)), homes[source]) ?: return null
                if ((candidate.source to candidate.url) in occupied || nextId == Long.MIN_VALUE) return null
                val localId = --nextId
                mangaDao.upsert(candidate.copy(id = localId))
                occupied += candidate.source to candidate.url
                addedWorks++
                return localId
            }

            val favDao = database.getFavouritesDao()
            for (fav in favourites) {
                if (fav.source !in configuredOnlineSources) continue
                val catId = catIdByName[fav.categoryName] ?: continue
                val mangaId = resolveMangaId(fav.source, fav.publicUrl, fav.work) ?: continue
                val local = favDao.find(mangaId, catId)
                val remote = FavouriteEntity(
                    mangaId = mangaId,
                    categoryId = catId,
                    sortKey = fav.sortKey,
                    isPinned = fav.pinned,
                    createdAt = fav.createdAt,
                    deletedAt = fav.deletedAt,
                    updatedAt = fav.updatedAt,
                    folder = fav.folder,
                )
                if (local == null || fav.updatedAt >= local.updatedAt || fav.deletedAt > local.deletedAt) {
                    favDao.upsert(remote)
                    favouritesChanged++
                }
            }

            val bmDao = database.getBookmarksDao()
            for (bm in bookmarks) {
                if (bm.source !in configuredOnlineSources) continue
                val mangaId = resolveMangaId(bm.source, bm.publicUrl, bm.work) ?: continue
                val existing = bmDao.find(mangaId, bm.pageId)
                if (existing == null || bm.createdAt >= existing.createdAt) {
                    bmDao.upsert(listOf(BookmarkEntity(
                        mangaId = mangaId,
                        pageId = bm.pageId,
                        chapterId = bm.chapterId,
                        page = bm.page,
                        scroll = bm.scroll,
                        imageUrl = bm.imageUrl,
                        createdAt = bm.createdAt,
                        percent = bm.percent,
                    )))
                    bookmarksChanged++
                }
            }
            LanProgressImportResult(
                changed = 0,
                addedWorks = addedWorks,
                categoriesChanged = categoriesChanged,
                favouritesChanged = favouritesChanged,
                bookmarksChanged = bookmarksChanged,
            )
        } }
    }

    suspend fun exportBatches(configuredOnlineSources: Set<String>): List<ByteArray> {
        val entries = database.useReaderConnection { connection -> connection.deferredTransaction {
            val history = database.getHistoryDao().findAllEntriesIncludingDeleted()
            val works = database.getMangaDao().findEntitiesByIds(history.map { it.mangaId }).associateBy { it.id }
            history.mapNotNull { row ->
                val work = works[row.mangaId] ?: return@mapNotNull null
                val progress = SyncHistory(row)
                if (work.source !in configuredOnlineSources ||
                    !LanProgressCodec.isSupportedIdentity(work.source, work.publicUrl) ||
                    !LanProgressCodec.isSupportedProgress(progress)
                ) return@mapNotNull null
                val metadata = if (includeWorks && LanWorkImport.hasReadingPosition(progress)) LanWorkImport.metadata(work) else null
                LanProgressEntry(work.source, work.publicUrl, progress, metadata)
            }.groupBy { it.source to it.publicUrl }.values.mapNotNull { it.singleOrNull() }
        } }
        val version = if (includeWorks) 2 else LanProgressBatch.CURRENT_VERSION
        return entries.chunked(if (includeWorks) 64 else 128).map {
            LanProgressCodec.encode(LanProgressBatch(version, it), includeWorks)
        }
    }

    suspend fun importBatch(payload: ByteArray, configuredOnlineSources: Set<String>): LanProgressImportResult {
        return importBatches(listOf(payload), configuredOnlineSources)
    }

    /** Validates the complete transfer before opening its atomic local transaction. */
    suspend fun importBatches(payloads: List<ByteArray>, configuredOnlineSources: Set<String>): LanProgressImportResult {
        require(payloads.size <= LanProgressExchange.MAX_BATCHES)
        require(payloads.sumOf { it.size.toLong() } <= LanProgressExchange.MAX_TRANSFER_BYTES.toLong())
        val entries = payloads.flatMap { LanProgressCodec.decode(it, includeWorks).entries }
        if (includeWorks) require(entries.distinctBy { it.source to it.publicUrl }.size == entries.size)
        // Resolve only enabled local providers, once per source and outside the SQLite transaction.
        val homes = entries.asSequence().filter { it.work != null && it.source in configuredOnlineSources }
            .map { it.source }.distinct().toList().associateWith { source ->
                try { declaredHomepage(source) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            }
        val candidates = entries.mapNotNull { remote -> LanWorkImport.candidate(remote, homes[remote.source]) }
        val candidatesByKey = candidates.associateBy { it.source to it.publicUrl }
        val counts = candidates.groupingBy { it.source to it.url }.eachCount()
        return database.useWriterConnection { connection -> connection.immediateTransaction {
            var changed = 0
            var unchanged = 0
            var unavailableSource = 0
            var missingWork = 0
            var ambiguousWork = 0
            val dao = database.getMangaDao()
            var addedWorks = 0
            var nextId = if (candidates.isEmpty()) 0L else minOf(dao.findMinId() ?: 0L, 0L)
            val occupied = dao.findLanInternalUrls(candidates.map { it.url }.distinct())
                .mapTo(hashSetOf()) { it.source to it.url }
            val matches = entries.asSequence()
                .filter { it.source in configuredOnlineSources }
                .map { it.publicUrl }
                .distinct()
                .chunked(500)
                .toList()
                .flatMap { dao.findLanIdentities(it) }
                .groupBy({ it.source to it.publicUrl }, { it.id })
            for (remote in entries) {
                val ids = matches[remote.source to remote.publicUrl]
                when {
                    remote.source !in configuredOnlineSources -> unavailableSource++
                    ids == null -> {
                        val candidate = candidatesByKey[remote.source to remote.publicUrl]
                        if (candidate == null || nextId == Long.MIN_VALUE) {
                            missingWork++
                        } else if ((candidate.source to candidate.url) in occupied ||
                            counts[candidate.source to candidate.url] != 1
                        ) {
                            ambiguousWork++
                        } else {
                            // Like Drive collision remapping, use the next free negative ID. A peer's
                            // numeric primary key is not an authority over the local library.
                            val localId = --nextId
                            dao.upsert(candidate.copy(id = localId))
                            check(database.applySyncedHistory(localId, remote.progress))
                            addedWorks++
                            changed++
                        }
                    }
                    ids.size != 1 -> ambiguousWork++
                    database.applySyncedHistory(ids.single(), remote.progress) -> changed++
                    else -> unchanged++
                }
            }
            LanProgressImportResult(changed, unchanged, unavailableSource, missingWork, ambiguousWork, addedWorks)
        } }
    }
}
