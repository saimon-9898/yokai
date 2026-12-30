package org.skepsun.kototoro.details.domain

import android.os.SystemClock
import android.text.Html
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import androidx.core.text.getSpans
import androidx.core.text.parseAsHtml
import coil3.request.CachePolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.runInterruptible
import org.skepsun.kototoro.core.model.getContentType
import org.skepsun.kototoro.core.model.isPornhwaMetadataEligible
import org.skepsun.kototoro.core.model.isManga
import org.skepsun.kototoro.core.model.isLocal
import org.skepsun.kototoro.core.model.isNsfw
import org.skepsun.kototoro.core.nav.ContentIntent
import org.skepsun.kototoro.core.os.NetworkState
import org.skepsun.kototoro.core.parser.CachingContentRepository
import org.skepsun.kototoro.core.parser.ContentDataRepository
import org.skepsun.kototoro.core.parser.ContentRepository
import org.skepsun.kototoro.core.parser.ParserContentRepository
import org.skepsun.kototoro.core.source.MihonModelRules
import org.skepsun.kototoro.core.ui.model.ContentOverride
import org.skepsun.kototoro.core.util.ext.sanitize
import org.skepsun.kototoro.core.util.ext.takeIfUsableImageUri
import org.skepsun.kototoro.details.data.ContentDetails
import org.skepsun.kototoro.details.data.pornhwadb.isBogusCharacterName
import org.skepsun.kototoro.explore.domain.RecoverContentUseCase
import org.skepsun.kototoro.local.data.LocalMangaRepository
import org.skepsun.kototoro.local.domain.model.LocalContent
import org.skepsun.kototoro.local.epub.expandDownloadedEpubChapters
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.util.nullIfEmpty
import org.skepsun.kototoro.parsers.util.recoverNotNull
import org.skepsun.kototoro.parsers.util.runCatchingCancellable
import javax.inject.Inject

internal fun Content.hasCompleteDetailsSnapshot(): Boolean {
    return !chapters.isNullOrEmpty() && description != null
}

private const val DETAILS_TRACE_TAG = "DetailsTrace"

/** Bounds for split-series episode merging; see mergeSplitSeriesEpisodesIfNeeded. */
private const val MAX_SERIES_SEARCH_PAGES = 5
private const val MAX_SERIES_EPISODES = 50

/** Komiic keeps its GraphQL comic id in `Content.url`; see [DetailsLoadUseCase.repairLostKomiicIdentity]. */
private const val KOMIIC_SOURCE_NAME = "KOMIIC"

private val Content.isKomiic: Boolean
    get() = source.name.equals(KOMIIC_SOURCE_NAME, ignoreCase = true)

private fun Content.traceSummary(): String {
    return "id=$id source=${source.name} locale=${source.locale} chapters=${chapters?.size ?: 0}"
}

class DetailsLoadUseCase @Inject constructor(
    private val mangaDataRepository: ContentDataRepository,
    private val localContentRepository: LocalMangaRepository,
    private val mangaRepositoryFactory: ContentRepository.Factory,
    private val recoverUseCase: RecoverContentUseCase,
    private val imageGetter: Html.ImageGetter,
    private val networkState: NetworkState,
    private val mangaDatabase: org.skepsun.kototoro.core.db.MangaDatabase,
    private val contentSourcesRepository: org.skepsun.kototoro.explore.data.ContentSourcesRepository,
) {

    operator fun invoke(
        intent: ContentIntent,
        force: Boolean,
        preferLocalWhenOffline: Boolean = false,
    ): Flow<ContentDetails> = flow {
        val intentManga = requireNotNull(mangaDataRepository.resolveIntent(intent, withChapters = true)) {
            "Cannot resolve intent $intent"
        }
        val repairedManga = repairLostKomiicIdentity(intentManga)
            ?: repairLostRemoteIdentity(intentManga)
        val manga = repairedManga ?: mangaDataRepository.resolveStoredContent(intentManga)
        android.util.Log.i(
            DETAILS_TRACE_TAG,
            "load.invoke intentId=${intent.mangaId} force=$force intentManga=${intentManga.traceSummary()} " +
                "repaired=${repairedManga?.traceSummary()} resolvedManga=${manga.traceSummary()}",
        )
        val override = mangaDataRepository.getOverride(manga.id)
        // A reader opened offline must not start fetching pages from the cached remote
        // chapter list before the local downloads have been applied. Without any download
        // that cached list is still needed: its pages may be readable from the page cache.
        val isOfflineReader = preferLocalWhenOffline && networkState.isOfflineOrRestricted()
        val savedContent = if (isOfflineReader && !manga.isLocal) {
            localContentRepository.findSavedContent(manga, withDetails = true)
        } else {
            null
        }
        if (!isOfflineReader || (!manga.isLocal && savedContent == null)) {
            emit(
                ContentDetails(
                    manga = manga,
                    localContent = null,
                    override = override,
                    description = manga.description?.parseAsHtml(withImages = false),
                    isLoaded = false,
                ),
            )
        }
        if (manga.isLocal) {
            loadLocal(manga, override, force)
        } else {
            loadRemote(manga, override, force, savedContent)
        }
    }.distinctUntilChanged()
        .flowOn(Dispatchers.Default)

    /**
     * Load local manga + try to load the linked remote one if network is not restricted
     * Suppress any network errors
     */
    private suspend fun FlowCollector<ContentDetails>.loadLocal(manga: Content, override: ContentOverride?, force: Boolean) {
        val skipNetworkLoad = !force && networkState.isOfflineOrRestricted()
        val loadedLocalDetails = localContentRepository.getDetails(manga)
        val localDetails = if (override?.coverUrl?.takeIfUsableImageUri() != null) {
            loadedLocalDetails
        } else {
            loadedLocalDetails.withFirstPageCoverFallback(localContentRepository)
        }
        emit(
            ContentDetails(
                manga = localDetails,
                localContent = null,
                override = override,
                description = localDetails.description?.parseAsHtml(withImages = false),
                isLoaded = skipNetworkLoad,
            ),
        )
        if (skipNetworkLoad) {
            return
        }
        val remoteContent = localContentRepository.getRemoteContent(manga)
        if (remoteContent == null || remoteContent.url.startsWith("file://")) {
            emit(
                ContentDetails(
                    manga = localDetails,
                    localContent = null,
                    override = override,
                    description = localDetails.description?.parseAsHtml(withImages = true),
                    isLoaded = true,
                ),
            )
        } else {
            val remoteDetails = getDetails(
                seed = remoteContent,
                force = force,
                hasCoverOverride = override?.coverUrl?.takeIfUsableImageUri() != null,
            ).getOrNull()
            val storedDetails = if (remoteDetails != null) {
                mangaDataRepository.updateContentSnapshot(remoteDetails)
            } else {
                null
            }
            if (storedDetails != null) {
                android.util.Log.d(
                    "DetailsLoadUseCase",
                    "loadLocal: remote fallback details ready, mangaId=${storedDetails.id}, chapters=${storedDetails.chapters?.size ?: 0}, localChapters=${localDetails.chapters?.size ?: 0}",
                )
            }
            emit(
                ContentDetails(
                    manga = storedDetails ?: remoteDetails ?: remoteContent,
                    localContent = LocalContent(localDetails),
                    override = override,
                    description = (storedDetails ?: remoteDetails ?: localDetails).description?.parseAsHtml(withImages = true),
                    isLoaded = true,
                ),
            )
        }
    }

    /**
     * Load remote manga + saved one if available
     * Throw network errors after loading local manga only
     */
    private suspend fun FlowCollector<ContentDetails>.loadRemote(
        manga: Content,
        override: ContentOverride?,
        force: Boolean,
        savedContent: LocalContent?,
    ) = coroutineScope {
        val localContent = savedContent ?: localContentRepository.findSavedContent(manga, withDetails = true)
        val cachedStoredContent = if (!force && manga.id != 0L) {
            mangaDataRepository.findContentById(manga.id, withChapters = true)
        } else {
            null
        }
        val hasCachedDetails = !force && cachedStoredContent?.hasCompleteDetailsSnapshot() == true

        val isOfflineOrRestricted = !force && networkState.isOfflineOrRestricted()
        val skipNetworkLoad = !force && (isOfflineOrRestricted || hasCachedDetails)
        val hasAlternativeCover = override?.coverUrl?.takeIfUsableImageUri() != null ||
            localContent?.manga?.coverUrl?.takeIfUsableImageUri() != null ||
            localContent?.manga?.largeCoverUrl?.takeIfUsableImageUri() != null
        val resolvedCachedStoredContent = if (
            skipNetworkLoad &&
            !isOfflineOrRestricted &&
            !hasAlternativeCover &&
            cachedStoredContent != null
        ) {
            val resolved = cachedStoredContent.withFirstPageCoverFallback()
            if (resolved != cachedStoredContent) {
                runCatchingCancellable { mangaDataRepository.updateContentSnapshot(resolved) }
                    .getOrDefault(resolved)
            } else {
                cachedStoredContent
            }
        } else {
            cachedStoredContent
        }
        android.util.Log.d(
            DETAILS_TRACE_TAG,
            "load.remote manga=${manga.traceSummary()} cached=${cachedStoredContent?.traceSummary()} " +
                "localContent=${localContent?.manga?.traceSummary()} skipNetworkLoad=$skipNetworkLoad " +
                "hasCachedDetails=$hasCachedDetails offline=$isOfflineOrRestricted",
        )

        if (skipNetworkLoad) {
            if (localContent != null) {
                val baseManga = expandEpubChaptersIfNeeded(resolvedCachedStoredContent ?: manga)
                emit(
                    ContentDetails(
                        manga = baseManga,
                        localContent = localContent,
                        override = override,
                        description = (cachedStoredContent?.description ?: localContent.manga.description ?: manga.description)?.parseAsHtml(withImages = true),
                        isLoaded = true,
                    ),
                )
                return@coroutineScope
            } else if (hasCachedDetails) {
                val cachedDetails = expandEpubChaptersIfNeeded(checkNotNull(resolvedCachedStoredContent))
                emit(
                    ContentDetails(
                        manga = cachedDetails,
                        localContent = null,
                        override = override,
                        description = cachedDetails.description?.parseAsHtml(withImages = true),
                        isLoaded = true,
                    ),
                )
                return@coroutineScope
            }
        }

        val remoteDeferred = async {
            getDetails(
                seed = manga,
                force = force,
                hasCoverOverride = override?.coverUrl?.takeIfUsableImageUri() != null,
            )
        }
        if (localContent != null) {
            emit(
                ContentDetails(
                    manga = cachedStoredContent ?: manga,
                    localContent = localContent,
                    override = override,
                    description = (cachedStoredContent?.description ?: localContent.manga.description ?: manga.description)?.parseAsHtml(withImages = true),
                    isLoaded = false,
                ),
            )
        }
        val remoteResult = remoteDeferred.await()
        android.util.Log.d(
            DETAILS_TRACE_TAG,
            "loadRemote: remoteDeferred completed for mangaId=${manga.id}, success=${remoteResult.isSuccess}, exception=${remoteResult.exceptionOrNull()?.javaClass?.simpleName}",
        )
        val remoteDetails = if (localContent != null) {
            // If we have local content, don't let network errors crash the flow
            remoteResult.getOrNull()
        } else {
            // No local fallback — propagate error
            remoteResult.getOrThrow()
        }
        if (remoteDetails != null) {
            val storedDetails = mangaDataRepository.updateContentSnapshot(remoteDetails)
            android.util.Log.d(
                DETAILS_TRACE_TAG,
                "loadRemote: remote details ready, mangaId=${storedDetails.id}, chapters=${storedDetails.chapters?.size ?: 0}, localChapters=${localContent?.manga?.chapters?.size ?: 0}",
            )
            emit(
                ContentDetails(
                    manga = storedDetails,
                    localContent = localContent,
                    override = override,
                    description = (storedDetails.description
                        ?: localContent?.manga?.description)?.parseAsHtml(withImages = true),
                    isLoaded = true,
                ),
            )
        } else if (localContent != null) {
            // Network failed but we have local content — mark as loaded with local data
            emit(
                ContentDetails(
                    manga = cachedStoredContent ?: manga,
                    localContent = localContent,
                    override = override,
                    description = (cachedStoredContent?.description ?: localContent.manga.description ?: manga.description)?.parseAsHtml(withImages = true),
                    isLoaded = true,
                ),
            )
        }
    }

    private suspend fun getDetails(
        seed: Content,
        force: Boolean,
        hasCoverOverride: Boolean,
    ) = runCatchingCancellable {
        val start = SystemClock.elapsedRealtime()
        val repository = mangaRepositoryFactory.create(seed.source)
        android.util.Log.i(
            DETAILS_TRACE_TAG,
            "load.provider start seed=${seed.traceSummary()} force=$force repository=${repository::class.java.name}",
        )

        // 对于EPUB源（NoveliaWenku等），强制从服务器获取最新章节列表
        // 这样可以确保未下载的EPUB临时章节不会丢失
        val isEpubSource = seed.source.name.contains("WENKU", ignoreCase = true) ||
                           seed.source.name.contains("EPUB", ignoreCase = true)
        val shouldForceRefresh = force || isEpubSource

        val manga = if (repository is CachingContentRepository) {
            repository.getDetails(seed, if (shouldForceRefresh) CachePolicy.WRITE_ONLY else CachePolicy.ENABLED)
        } else {
            repository.getDetails(seed)
        }
        android.util.Log.d(
            DETAILS_TRACE_TAG,
            "getDetails: repository returned in ${SystemClock.elapsedRealtime() - start}ms for mangaId=${seed.id}",
        )

        android.util.Log.d("DetailsLoadUseCase", "getDetails: source=${seed.source.name}, isEpubSource=$isEpubSource, force=$force, shouldForceRefresh=$shouldForceRefresh")
        android.util.Log.d("DetailsLoadUseCase", "getDetails: manga has ${manga.chapters?.size ?: 0} chapters from server")
        android.util.Log.d(
            "DetailsLoadUseCase",
            "getDetails: mangaId=${manga.id}, url=${manga.url}, branches=${manga.chapters.orEmpty().groupBy { it.branch }.mapValues { it.value.size }}",
        )
        android.util.Log.d(
            "DetailsLoadUseCase",
            "getDetails: first chapters=${manga.chapters.orEmpty().take(3).map { "${it.id}|${it.branch}|${it.title}|${it.url}" }}",
        )

        // 检查是否有EPUB内部章节需要加载
        val expanded = expandEpubChaptersIfNeeded(manga)
        val grouped = mergeSplitSeriesEpisodesIfNeeded(expanded, repository)
        val enriched = enrichHentaiMetadataIfNeeded(grouped)
        val resolved = if (hasCoverOverride) {
            enriched
        } else {
            enriched.withFirstPageCoverFallback(repository)
        }
        android.util.Log.d(
            "DetailsLoadUseCase",
            "getDetails: returning manga with ${resolved.chapters?.size ?: 0} chapters after post-processing, totalCost=${SystemClock.elapsedRealtime() - start}ms",
        )
        resolved
    }.recoverNotNull { e ->
        if (e is NotFoundException) {
            recoverUseCase(seed)
        } else {
            null
        }
    }

    /**
     * Restores the remote identity of a Komiic record that lost part of it.
     *
     * Komiic chapters keep their comic id in `ContentChapter.branch` (so image requests can restore
     * the Referer) while `url` carries that same id for the GraphQL queries. A record whose url was
     * blanked by an old url-less snapshot write can therefore still be rebuilt from its own stored
     * chapter rows, and the recovered id is written back onto the anchored row. Records whose url
     * survived but never stored a public url (older imports) get that url back, which is what the
     * "open in browser" action and the public-url identity match rely on.
     *
     * The stored chapter rows are the only trusted source for the id: chapters attached to the
     * navigation payload are display data and may belong to another work. The repair also refuses to
     * guess when the stored chapters name more than one comic id, and never builds a url from a value
     * that is not a Komiic comic id.
     */
    private suspend fun repairLostKomiicIdentity(content: Content): Content? {
        if (content.id == 0L || content.isLocal || !content.isKomiic) {
            return null
        }
        val needsComicId = content.url.isBlank()
        if (!needsComicId && content.publicUrl.isNotBlank()) {
            return null
        }
        val comicId = if (needsComicId) {
            recoverKomiicComicId(content) ?: return null
        } else {
            content.url.trim()
        }
        if (comicId.isEmpty() || !comicId.all(Char::isDigit)) {
            return null
        }
        val repository = runCatchingCancellable { mangaRepositoryFactory.create(content.source) }.getOrNull()
        val parserRepository = repository as? ParserContentRepository ?: return null
        val repaired = content.copy(
            url = comicId,
            // Same shape KomiicParser builds for a comic: "/comic/$id".toAbsoluteUrl(domain).
            publicUrl = "https://${parserRepository.domain}/comic/$comicId",
        )
        android.util.Log.w(
            DETAILS_TRACE_TAG,
            "load.repair restored Komiic identity for mangaId=${content.id}: comicId=$comicId",
        )
        return runCatchingCancellable {
            mangaDataRepository.updateContentSnapshotAtAnchor(repaired, content.id)
        }.getOrNull()
    }

    /**
     * Recovers historical rows whose generic remote identity was completely erased.
     *
     * Most parsers fail before producing [NotFoundException] when handed an empty content key, so
     * the normal error recovery in [getDetails] is never reached. Search the original source by the
     * persisted title first and let [RecoverContentUseCase] write the resolved identity back onto
     * the same local row.
     */
    private suspend fun repairLostRemoteIdentity(content: Content): Content? {
        if (
            content.id == 0L ||
            content.isLocal ||
            content.url.isNotBlank() ||
            content.publicUrl.isNotBlank()
        ) {
            return null
        }
        return recoverUseCase(content)?.takeIf { recovered ->
            recovered.url.isNotBlank() || recovered.publicUrl.isNotBlank()
        }
    }

    /** The stored chapters must unanimously name one comic id; a payload-supplied list is never used. */
    private suspend fun recoverKomiicComicId(content: Content): String? {
        return mangaDataRepository.findContentById(content.id, withChapters = true)
            ?.chapters
            ?.mapNotNull { it.branch?.trim()?.takeIf(String::isNotEmpty) }
            ?.distinct()
            ?.singleOrNull()
    }

    private suspend fun Content.withFirstPageCoverFallback(repository: ContentRepository? = null): Content {
        if (
            coverUrl?.takeIfUsableImageUri() != null ||
            largeCoverUrl?.takeIfUsableImageUri() != null ||
            !source.getContentType().isManga()
        ) {
            return this
        }
        val firstChapter = chapters?.firstOrNull() ?: return this
        val fallbackCoverUrl = runCatchingCancellable {
            val contentRepository = repository ?: mangaRepositoryFactory.create(source)
            val firstPage = contentRepository.getPages(firstChapter).firstOrNull()
                ?: return@runCatchingCancellable null
            runCatchingCancellable { contentRepository.getPageUrl(firstPage) }
                .getOrNull()
                ?.takeIfUsableImageUri()
                ?: firstPage.preview?.takeIfUsableImageUri()
        }.getOrNull() ?: return this
        return copy(
            coverUrl = fallbackCoverUrl,
            largeCoverUrl = fallbackCoverUrl,
        )
    }

    /**
     * 如果manga有EPUB下载章节，从数据库加载内部章节并展开
     *
     * 策略：
     * 1. 对于已下载的EPUB（有内部章节映射），用内部章节替换父章节
     * 2. 对于未下载的EPUB，保留原始下载章节
     * 3. 保留父章节的volume和branch信息到内部章节
     */
    private suspend fun expandEpubChaptersIfNeeded(manga: Content): Content {
        val chapters = manga.chapters ?: return manga

        // 从数据库加载所有内部章节映射
        // 不再依赖URL模式检测，直接查询数据库
        val epubChapterMappingDao = mangaDatabase.getEpubChapterMappingDao()
        val allMappings = epubChapterMappingDao.findByContentId(manga.id)

        if (allMappings.isEmpty()) return manga
        return manga.copy(chapters = chapters.expandDownloadedEpubChapters(allMappings))
    }

    private suspend fun String.parseAsHtml(withImages: Boolean): CharSequence? = if (withImages) {
        runInterruptible(Dispatchers.IO) {
            parseAsHtml(imageGetter = imageGetter)
        }?.filterSpans()
    } else {
        runInterruptible(Dispatchers.Default) {
            parseAsHtml()
        }?.filterSpans()?.sanitize()
    }?.trim()?.nullIfEmpty()

    private fun Spanned?.filterSpans(): Spanned? {
        val spannable = SpannableString.valueOf(this ?: return null)
        val spans = spannable.getSpans<ForegroundColorSpan>()
        for (span in spans) {
            spannable.removeSpan(span)
        }
        return spannable
    }

    /**
     * For hentai manga/manhwa, prefer PornhwaDB as default metadata source when installed.
     * Merges PornhwaDB metadata (description, tags, authors/actress, cover, chapter metadata)
     * while keeping the selected media source as the content source for playback/reading.
     */
    private suspend fun enrichHentaiMetadataIfNeeded(manga: Content): Content {
        // Local (downloaded/imported) titles carry no NSFW source flag; their persisted
        // ADULT rating — or adult tags from the source index — is the eligibility signal.
        // Index-less imported titles have no rating at all, so isNsfw() (tags) must count too.
        val isAdultLocal = manga.isLocal &&
            (manga.contentRating == org.skepsun.kototoro.parsers.model.ContentRating.ADULT ||
                manga.isNsfw())
        if (manga.isLocal && !isAdultLocal) return manga
        if (manga.source.name.contains("pornhwadb", ignoreCase = true)) return manga

        val enabledSources = runCatchingCancellable {
            contentSourcesRepository.getEnabledSources()
        }.getOrNull().orEmpty()
        // Cache/DB snapshots reconstruct the source by name, which loses the
        // NSFW flag (anonymous MIHON sources report MANGA); resolve the real
        // source by name before deciding PornhwaDB eligibility.
        val resolvedSource = enabledSources.firstOrNull {
            it.name.equals(manga.source.name, ignoreCase = true)
        }
        if (!isAdultLocal && !manga.source.isPornhwaMetadataEligible() &&
            resolvedSource?.isPornhwaMetadataEligible() != true
        ) {
            return manga
        }

        val pornhwaSource = enabledSources.firstOrNull { source ->
            source.name.contains("pornhwadb", ignoreCase = true) || source.name.contains("pornhwa", ignoreCase = true)
        }
        if (pornhwaSource == null) {
            return enrichFromBuiltInPornhwaDb(manga)
        }

        val metaRepo = runCatchingCancellable { mangaRepositoryFactory.create(pornhwaSource) }.getOrNull()
            ?: return enrichFromBuiltInPornhwaDb(manga)
        val query = manga.title.trim().takeIf { it.length >= 2 } ?: return manga
        val candidates = runCatchingCancellable {
            val sort = runCatchingCancellable { metaRepo.sortOrders.firstOrNull() }.getOrNull()
            metaRepo.getList(0, sort, ContentListFilter(query = query))
        }.getOrNull().orEmpty()
        if (candidates.isEmpty()) return enrichFromBuiltInPornhwaDb(manga)

        val normalized = normalizeSeriesTitle(query)
        val match = candidates.firstOrNull { normalizeSeriesTitle(it.title) == normalized }
            ?: candidates.firstOrNull { normalizeSeriesTitle(it.title).contains(normalized) || normalized.contains(normalizeSeriesTitle(it.title)) }
            ?: return enrichFromBuiltInPornhwaDb(manga)

        val metaDetails = runCatchingCancellable { metaRepo.getDetails(match) }.getOrNull()
            ?: return enrichFromBuiltInPornhwaDb(manga)

        val mergedTags = (metaDetails.tags + manga.tags).distinctBy { it.key.lowercase() }.toSet()
        val mergedAuthors = (metaDetails.authors + manga.authors).filter { it.isNotBlank() }.toSet()
        val mergedDescription = when {
            !metaDetails.description.isNullOrBlank() && !manga.description.isNullOrBlank() ->
                metaDetails.description + "\n\n" + manga.description
            !metaDetails.description.isNullOrBlank() -> metaDetails.description
            else -> manga.description
        }
        val mergedChapters = when {
            !metaDetails.chapters.isNullOrEmpty() && manga.chapters.isNullOrEmpty() -> metaDetails.chapters
            !metaDetails.chapters.isNullOrEmpty() && !manga.chapters.isNullOrEmpty() -> {
                // Keep media chapters but enrich titles/tags when counts match.
                val media = manga.chapters.orEmpty()
                val meta = metaDetails.chapters.orEmpty()
                if (media.size == meta.size) {
                    media.mapIndexed { index, ch ->
                        val m = meta[index]
                        ch.copy(
                            title = ch.title ?: m.title,
                            scanlator = ch.scanlator ?: m.scanlator,
                            uploadDate = if (ch.uploadDate != 0L) ch.uploadDate else m.uploadDate,
                        )
                    }
                } else media
            }
            else -> manga.chapters
        }

        android.util.Log.i(
            DETAILS_TRACE_TAG,
            "enrichHentaiMetadata: merged PornhwaDB metadata for '${'$'}{manga.title}' from '${'$'}{match.title}'",
        )
        return manga.copy(
            coverUrl = manga.coverUrl ?: metaDetails.coverUrl,
            largeCoverUrl = manga.largeCoverUrl ?: metaDetails.largeCoverUrl,
            description = mergedDescription,
            tags = mergedTags,
            authors = mergedAuthors,
            state = manga.state ?: metaDetails.state,
            rating = if (manga.rating > 0f) manga.rating else metaDetails.rating,
            chapters = mergedChapters,
        )
    }

    private suspend fun enrichFromBuiltInPornhwaDb(manga: Content): Content {
        val query = manga.title.trim().takeIf { it.length >= 2 } ?: return manga
        val slugFromUrl = Regex("""pornhwadb\.com/pornhwa/(?:\d+/)?([^/?#]+)""", RegexOption.IGNORE_CASE)
            .find(manga.publicUrl ?: manga.url)?.groupValues?.getOrNull(1)
        // Local titles may carry folder artifacts ("Title 1" duplicate folders, "18 …"
        // source prefixes) that slugify to non-existent PornhwaDB slugs: try the exact
        // slug first, then the de-numbered variant.
        val slugCandidates = if (slugFromUrl != null) {
            listOfNotNull(slugFromUrl.takeIf { it.length >= 2 })
        } else {
            org.skepsun.kototoro.details.data.pornhwadb.pornhwaSlugCandidates(query)
        }
        if (slugCandidates.isEmpty()) return manga
        val meta = slugCandidates.firstNotNullOfOrNull { slug ->
            runCatchingCancellable {
                val client = okhttp3.OkHttpClient.Builder().build()
                org.skepsun.kototoro.details.data.pornhwadb.PornhwaDbMetadataService(client)
                    .fetchBySlug(slug)
            }.getOrNull()
        } ?: return manga

        val mergedTags = (meta.tags.map { tag ->
            org.skepsun.kototoro.parsers.model.ContentTag(title = tag, key = "pornhwadb:${tag.lowercase().replace(' ', '-')}", source = manga.source)
        } + manga.tags).distinctBy { it.title.lowercase() }.toSet()

        // Scene tags/characters are attached to chapter rows from PornhwaDbCache by the
        // chapter-list pipeline; keep the media source's own chapter titles/scanlators intact.
        org.skepsun.kototoro.details.data.pornhwadb.PornhwaDbCache.put(meta, aliasTitle = manga.title)
        val mergedChapters = manga.chapters

        val mergedDescription = buildString {
            append(meta.descriptionLike())
            val desc = manga.description?.trim().orEmpty()
            if (desc.isNotBlank()) {
                if (isNotEmpty()) append("\n\n")
                append(desc)
            }
        }.ifBlank { manga.description }

        android.util.Log.i(DETAILS_TRACE_TAG, "enrichHentaiMetadata: built-in PornhwaDB metadata applied for '${manga.title}' -> '${meta.title}' (chapters=${meta.chapters.size}, chars=${meta.characters.size})")
        return manga.copy(
            description = mergedDescription,
            tags = mergedTags,
            rating = if (manga.rating > 0f) manga.rating else (meta.rating?.substringBefore('/')?.trim()?.toFloatOrNull()?.div(5f) ?: manga.rating),
            chapters = mergedChapters,
        )
    }

    private fun org.skepsun.kototoro.details.data.pornhwadb.PornhwaDbMetadata.descriptionLike(): String = buildString {
        rating?.let { append("Rating: ").append(it) }
        if (tags.isNotEmpty()) {
            if (isNotEmpty()) append('\n')
            append("Tags: ").append(tags.take(12).joinToString(", "))
        }
        if (characters.isNotEmpty()) {
            if (isNotEmpty()) append('\n')
            append("Characters: ").append(characters.filter { !it.name.isBogusCharacterName() }.take(12).joinToString { it.name })
        }
        if (chapters.isNotEmpty()) {
            if (isNotEmpty()) append('\n')
            append("PornhwaDB chapters: ").append(chapters.size)
        }
    }

    /**
     * Generic fix for sources that expose multi-episode/collection manga as separate entries
     * (e.g. HentaiRead lists "boku no kaa-san, boku no suki na hito 1" .. "... 9" as individual
     * manga). Opening any numbered entry must show one manga page (base title) whose episode
     * list contains every sibling episode in order.
     *
     * Trigger: the title ends with an episode number and the source returned at most one
     * native chapter. (HentaiRead returns exactly one synthetic chapter for a numbered entry
     * with no collection listing, so an empty-chapters-only check never merged anything.)
     * Sources that already return >= 2 native chapters keep their own list untouched.
     * Conservative: merging requires the exact normalized base title, >= 2 distinct episode
     * numbers, and the current item among the search siblings (see SeriesEpisodeGrouping).
     */
    private suspend fun mergeSplitSeriesEpisodesIfNeeded(
        manga: Content,
        repository: ContentRepository,
    ): Content {
        if (manga.isLocal) return manga
        val type = manga.source.getContentType()
        if (type == org.skepsun.kototoro.parsers.model.ContentType.VIDEO ||
            type == org.skepsun.kototoro.parsers.model.ContentType.HENTAI_VIDEO ||
            type == org.skepsun.kototoro.parsers.model.ContentType.NOVEL ||
            type == org.skepsun.kototoro.parsers.model.ContentType.HENTAI_NOVEL
        ) {
            return manga
        }
        if ((manga.chapters?.size ?: 0) >= 2) return manga
        // Numbered entry ("... 1") or the unnumbered base entry itself ("Hametsu no Itte",
        // treated as episode 0 when numbered siblings exist). Language markers are
        // stripped for the base, so multi-language variants search as one work.
        val parsed = SeriesEpisodeGrouping.parseEpisodeSuffix(manga.title)
        val baseTitle = parsed?.baseTitle ?: SeriesEpisodeGrouping.seriesBaseTitle(manga.title)
        if (baseTitle.length < 3) return manga

        val sort = runCatchingCancellable { repository.sortOrders.firstOrNull() }.getOrNull()
        // Full base first (exact source search), then progressively looser fallbacks for
        // sources whose search chokes on punctuation. Bounded: <= 3 queries x 5 pages.
        // An unnumbered entry gets a single exact-title search: enough to prove whether
        // numbered siblings exist, without extra requests on ordinary one-chapter titles.
        val queries = if (parsed == null) {
            listOf(baseTitle)
        } else {
            listOf(
                baseTitle,
                baseTitle.substringBefore(',').trim(),
                baseTitle.replace(Regex("[\\p{Punct}]+"), " ").replace(Regex("\\s+"), " ").trim(),
            ).filter { it.length >= 3 }.distinct()
        }

        for (query in queries) {
            val siblings = searchSeriesSiblings(repository, query, sort)
            if (siblings.isEmpty()) continue
            val grouped = SeriesEpisodeGrouping.groupEpisodes(
                currentTitle = manga.title,
                currentUrl = manga.url,
                currentId = manga.id,
                candidates = siblings,
                titleOf = Content::title,
                urlOf = Content::url,
                idOf = Content::id,
            ) ?: continue

            val chapters = grouped.take(MAX_SERIES_EPISODES).map { episode ->
                resolveSeriesEpisodeChapter(episode.candidate, episode.episodeNumber, episode.language, repository)
            }.distinctBy { it.url }
            if (chapters.size < 2) continue
            android.util.Log.i(
                DETAILS_TRACE_TAG,
                "mergeSplitSeriesEpisodes: merged ${chapters.size} episodes for base='$baseTitle' current='${manga.title}' query='$query'",
            )
            return manga.copy(
                title = baseTitle,
                chapters = chapters,
            )
        }
        return manga
    }

    /**
     * Pages through one search query collecting siblings. Honors the repository paging
     * mode (OFFSET: offset = items already loaded; PAGE_INDEX: offset = 0-based page),
     * stops on an empty page or a page adding nothing new, and caps at
     * [MAX_SERIES_SEARCH_PAGES] pages so a details load stays bounded.
     */
    private suspend fun searchSeriesSiblings(
        repository: ContentRepository,
        query: String,
        sort: SortOrder?,
    ): List<Content> {
        val collected = ArrayList<Content>()
        val seen = HashSet<String>()
        var pageIndex = 0
        while (pageIndex < MAX_SERIES_SEARCH_PAGES) {
            val offset = when (repository.listPagingMode) {
                ContentRepository.ListPagingMode.PAGE_INDEX -> pageIndex
                else -> collected.size
            }
            val batch = runCatchingCancellable {
                repository.getList(offset, sort, ContentListFilter(query = query))
            }.getOrNull().orEmpty()
            if (batch.isEmpty()) break
            var added = 0
            for (item in batch) {
                val identity = item.url.takeIf { it.isNotBlank() }?.let { "url:$it" } ?: "id:${item.id}"
                if (seen.add(identity)) {
                    collected.add(item)
                    added++
                }
            }
            if (added == 0) break
            pageIndex++
        }
        return collected
    }

    /**
     * Turns one numbered sibling entry into a readable episode chapter. Prefer the
     * sibling's own details: when it has exactly one native chapter, reuse that chapter
     * (real url/id/sourceData, so page loading works on sources that need a genuine
     * chapter) renumbered to the episode number. Otherwise fall back to treating the
     * sibling entry itself as the episode, with a chapter id derived from its url.
     */
    private suspend fun resolveSeriesEpisodeChapter(
        item: Content,
        episodeNumber: Float,
        language: DetectedLanguage?,
        repository: ContentRepository,
    ): ContentChapter {
        val resolved = runCatchingCancellable { repository.getDetails(item) }.getOrNull()
        val onlyChapter = resolved?.chapters?.singleOrNull()
        if (onlyChapter != null) {
            return onlyChapter.copy(
                number = episodeNumber,
                title = item.title,
                // Detected language becomes the chapter branch, so the details chapter
                // list groups languages (and lets the reader switch between them).
                branch = language?.label ?: onlyChapter.branch,
            )
        }
        return ContentChapter(
            id = MihonModelRules.chapterId(item.url, item.source.name),
            title = item.title,
            number = episodeNumber,
            volume = 0,
            url = item.url,
            scanlator = null,
            uploadDate = 0L,
            branch = language?.label,
            source = item.source,
        )
    }

    private fun normalizeSeriesTitle(value: String): String =
        SeriesEpisodeGrouping.normalizeSeriesTitle(value)
}
