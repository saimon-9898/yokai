package org.skepsun.kototoro.aiagent.domain

import dagger.Reusable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.skepsun.kototoro.core.model.FavouriteCategory
import org.skepsun.kototoro.core.parser.ContentDataRepository
import org.skepsun.kototoro.core.parser.ContentRepository
import org.skepsun.kototoro.core.prefs.AppSettings
import org.skepsun.kototoro.core.prefs.TriStateOption
import org.skepsun.kototoro.download.ui.worker.DownloadTask
import org.skepsun.kototoro.download.ui.worker.DownloadWorker
import org.skepsun.kototoro.download.ui.worker.ExecutionChapterRef
import org.skepsun.kototoro.explore.data.ContentSourcesRepository
import org.skepsun.kototoro.favourites.domain.FavouritesRepository
import org.skepsun.kototoro.history.data.HistoryRepository
import org.skepsun.kototoro.local.data.LocalStorageManager
import org.skepsun.kototoro.local.data.index.LocalContentIndex
import org.skepsun.kototoro.local.data.StorageContentKind
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.parsers.util.longHashCode
import org.skepsun.kototoro.parsers.util.runCatchingCancellable
import org.skepsun.kototoro.search.domain.SearchKind
import org.skepsun.kototoro.search.domain.SearchV2Helper
import javax.inject.Inject

class AiToolException(message: String) : Exception(message)

data class AiToolDef(
    val name: String,
    val description: String,
    val inputSchema: JsonObject,
    /** Write actions are confirmed by the user in the in-app chat (unless confirmation is disabled). */
    val write: Boolean = false,
)

private fun JsonObject?.str(key: String): String? =
    this?.get(key)?.let { (it as? JsonPrimitive)?.contentOrNull }?.takeIf { it.isNotBlank() }

private fun JsonObject?.int(key: String): Int? =
    this?.get(key)?.let { (it as? JsonPrimitive)?.intOrNull }

private fun JsonObject?.long(key: String): Long? =
    this?.get(key)?.let { (it as? JsonPrimitive)?.longOrNull }

private fun JsonObject?.double(key: String): Double? =
    this?.get(key)?.let { (it as? JsonPrimitive)?.doubleOrNull }

private fun JsonObject?.bool(key: String): Boolean? =
    this?.get(key)?.let { (it as? JsonPrimitive)?.booleanOrNull }

private fun JsonObject?.longArray(key: String): List<Long> =
    (this?.get(key) as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.longOrNull }.orEmpty()

private fun JsonObject?.doubleArray(key: String): List<Double> =
    (this?.get(key) as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.doubleOrNull }.orEmpty()

private fun prop(type: String, description: String): JsonObject = buildJsonObject {
    put("type", type)
    put("description", description)
}

private fun schema(vararg props: Pair<String, JsonObject>, required: List<String> = emptyList()): JsonObject =
    buildJsonObject {
        put("type", "object")
        putJsonObjectProps(props.toMap())
        if (required.isNotEmpty()) {
            putJsonArray("required") { required.forEach { add(it) } }
        }
    }

private fun kotlinx.serialization.json.JsonObjectBuilder.putJsonObjectProps(props: Map<String, JsonObject>) {
    put("properties", buildJsonObject { props.forEach { (k, v) -> put(k, v) } })
}

/**
 * Every app action the AI agent (in-app chat or external MCP client such as OpenCode) can perform.
 * Content references are resolved uniformly: a library [content_id], or a source name plus a
 * title/URL which is searched live on that source.
 */
@Reusable
class AiTools @Inject constructor(
    private val favouritesRepository: FavouritesRepository,
    private val historyRepository: HistoryRepository,
    private val sourcesRepository: ContentSourcesRepository,
    private val searchHelperFactory: SearchV2Helper.Factory,
    private val repositoryFactory: ContentRepository.Factory,
    private val dataRepository: ContentDataRepository,
    private val downloadScheduler: DownloadWorker.Scheduler,
    private val storageManager: LocalStorageManager,
    private val settings: AppSettings,
    private val localContentIndex: LocalContentIndex,
) {

    fun definitions(): List<AiToolDef> = listOf(
        AiToolDef(
            name = "list_library",
            description = "List titles in the user's favourites library (id, title, source, type). Use search_library to find a specific title.",
            inputSchema = schema(
                "limit" to prop("integer", "Max titles to return (default 50, max 200)"),
            ),
        ),
        AiToolDef(
            name = "search_library",
            description = "Search the user's favourites library by title.",
            inputSchema = schema(
                "query" to prop("string", "Title text to search for"),
                "limit" to prop("integer", "Max results (default 20)"),
                required = listOf("query")),
        ),
        AiToolDef(
            name = "list_history",
            description = "List recently read/watched titles from reading history, most recent first.",
            inputSchema = schema(
                "limit" to prop("integer", "Max entries (default 20)"),
            ),
        ),
        AiToolDef(
            name = "get_reading_progress",
            description = "Get reading progress (last chapter/page/percent) for a library title by content_id.",
            inputSchema = schema(
                "content_id" to prop("string", "Library content id (from list_library/search results)"),
                required = listOf("content_id")),
        ),
        AiToolDef(
            name = "list_sources",
            description = "List enabled content sources (name, locale, content type). Use a source name in search_sources/get_details/download_chapters.",
            inputSchema = schema(),
        ),
        AiToolDef(
            name = "search_sources",
            description = "Search online content sources by title. Optionally restrict to one source by its exact name. Returns titles with content_id (valid only inside the app library), source name and url to pass to get_details/download_chapters.",
            inputSchema = schema(
                "query" to prop("string", "Title to search for"),
                "source_name" to prop("string", "Optional exact source name (from list_sources)"),
                "limit" to prop("integer", "Max results (default 10, max 50)"),
                "max_sources" to prop("integer", "Max sources to query when source_name is omitted (default 8, max 20)"),
                required = listOf("query")),
        ),
        AiToolDef(
            name = "get_details",
            description = "Get full details and chapter list for a title. Identify it by content_id (library) or by source_name + title (searches that source live) or source_name + url.",
            inputSchema = schema(
                "content_id" to prop("string", "Library content id"),
                "source_name" to prop("string", "Exact source name"),
                "title" to prop("string", "Title to search for on that source"),
                "url" to prop("string", "Content url on that source"),
            ),
        ),
        AiToolDef(
            name = "add_to_favourites",
            description = "Add a title to the favourites library (default category). Identify it like get_details.",
            inputSchema = schema(
                "content_id" to prop("string", "Library content id"),
                "source_name" to prop("string", "Exact source name"),
                "title" to prop("string", "Title to search for on that source"),
                "url" to prop("string", "Content url on that source"),
                required = emptyList()),
            write = true,
        ),
        AiToolDef(
            name = "remove_from_favourites",
            description = "Remove a title from the favourites library by content_id, or by title (searched in the library).",
            inputSchema = schema(
                "content_id" to prop("string", "Library content id"),
                "title" to prop("string", "Library title to remove"),
            ),
            write = true,
        ),
        AiToolDef(
            name = "download_chapters",
            description = "Download chapters of a title in the background. Identify it like get_details. Select chapters with chapter_numbers (e.g. [1,2,3]) and/or from_number/to_number inclusive range, or chapter_ids; omit selectors to download all chapters (max 100).",
            inputSchema = schema(
                "content_id" to prop("string", "Library content id"),
                "source_name" to prop("string", "Exact source name"),
                "title" to prop("string", "Title to search for on that source"),
                "url" to prop("string", "Content url on that source"),
                "chapter_numbers" to prop("array", "Chapter numbers to download"),
                "from_number" to prop("number", "First chapter number (inclusive)"),
                "to_number" to prop("number", "Last chapter number (inclusive)"),
                "chapter_ids" to prop("array", "Chapter ids (from get_details)"),
                "allow_metered_network" to prop("boolean", "Allow downloads on metered/mobile network (default follows app setting)"),
            ),
            write = true,
        ),
        AiToolDef(
            name = "list_downloads",
            description = "List current and recent download jobs with their state.",
            inputSchema = schema(),
        ),
        AiToolDef(
            name = "cancel_downloads",
            description = "Cancel running downloads: all of them, or only downloads of one title when content_id is given.",
            inputSchema = schema(
                "content_id" to prop("string", "Optional library content id to cancel only its downloads"),
            ),
            write = true,
        ),
        AiToolDef(
            name = "get_storage_info",
            description = "Show configured storage folders for manga, novel and video and whether each is set.",
            inputSchema = schema(),
        ),
    )

    suspend fun execute(name: String, args: JsonObject): String {
        return when (name) {
            "list_library" -> itemsJson(favouritesRepository.getAllContent().take(limit(args, 50)))
            "search_library" -> itemsJson(
                favouritesRepository.search(args.str("query") ?: throw AiToolException("query is required"), SearchKind.TITLE, limit(args, 20)),
            )
            "list_history" -> itemsJson(historyRepository.getList(0, limit(args, 20)))
            "get_reading_progress" -> readingProgress(args)
            "list_sources" -> sourcesJson()
            "search_sources" -> searchSources(args)
            "get_details" -> detailsJson(resolveContent(args))
            "add_to_favourites" -> addToFavourites(args)
            "remove_from_favourites" -> removeFromFavourites(args)
            "download_chapters" -> downloadChapters(args)
            "list_downloads" -> listDownloads()
            "cancel_downloads" -> cancelDownloads(args)
            "get_storage_info" -> storageInfo()
            else -> throw AiToolException("Unknown tool: $name")
        }
    }

    private fun limit(args: JsonObject, default: Int): Int =
        (args.int("limit") ?: default).coerceIn(1, 200)

    private fun itemsJson(contents: List<Content>): String = buildJsonObject {
        put("count", contents.size)
        putJsonArray("items") { contents.forEach { add(summaryJson(it)) } }
    }.toString()

    private fun summaryJson(content: Content): JsonObject = buildJsonObject {
        put("id", content.id.toString())
        put("title", content.title)
        put("source", content.source.name)
        put("type", content.source.contentType.name)
        put("url", content.url)
        put("public_url", content.publicUrl)
        content.authors.takeIf { it.isNotEmpty() }?.let { put("authors", it.joinToString(", ")) }
        content.coverUrl?.takeIf { it.isNotBlank() }?.let { put("cover_url", it) }
        content.rating.takeIf { it > 0f }?.let { put("rating", it.toDouble()) }
        content.chapters?.let { put("chapters_count", it.size) }
    }

    private fun detailsJson(content: Content): String = buildJsonObject {
        put("content", summaryJson(content))
        content.description?.takeIf { it.isNotBlank() }?.let { put("description", it.take(2000)) }
        val chapters = content.chapters.orEmpty()
        put("chapters_count", chapters.size)
        putJsonArray("chapters") {
            chapters.take(200).forEach { chapter ->
                add(buildJsonObject {
                    put("id", chapter.id.toString())
                    put("number", chapter.number.toDouble())
                    put("title", chapter.title)
                    chapter.volume.takeIf { it > 0 }?.let { put("volume", it) }
                })
            }
        }
    }.toString()

    private suspend fun readingProgress(args: JsonObject): String {
        val id = args.long("content_id") ?: throw AiToolException("content_id is required")
        val content = dataRepository.findContentById(id, withChapters = false)
            ?: runCatchingCancellable { localContentIndex.get(id, withDetails = false)?.manga }.getOrNull()
            ?: throw AiToolException("No library title with content_id $id")
        val history = historyRepository.getOne(content)
            ?: return buildJsonObject {
                put("content_id", id.toString())
                put("title", content.title)
                put("progress", "none recorded")
            }.toString()
        return buildJsonObject {
            put("content_id", id.toString())
            put("title", content.title)
            put("chapter_id", history.chapterId)
            put("page", history.page)
            put("percent", history.percent.toDouble())
            put("chapters_count", history.chaptersCount)
            put("updated_at", history.updatedAt.toString())
        }.toString()
    }

    private suspend fun sourcesJson(): String {
        val sources = sourcesRepository.getEnabledSources()
        return buildJsonObject {
            put("count", sources.size)
            putJsonArray("sources") {
                sources.forEach { source ->
                    add(buildJsonObject {
                        put("name", source.name)
                        put("locale", source.locale)
                        put("type", source.contentType.name)
                    })
                }
            }
        }.toString()
    }

    private suspend fun findSource(name: String): ContentSource? {
        val all = runCatchingCancellable {
            sourcesRepository.queryAllSources(includeDisabledSources = true)
        }.getOrNull().orEmpty()
        return all.firstOrNull { it.name.equals(name, ignoreCase = true) }
            ?: sourcesRepository.getEnabledSources().firstOrNull { it.name.equals(name, ignoreCase = true) }
    }

    private suspend fun searchOneSource(source: ContentSource, query: String): List<Content> {
        val result = withTimeoutOrNull(20_000) {
            runCatchingCancellable {
                searchHelperFactory.create(source).invoke(query, SearchKind.TITLE, null)
            }.getOrNull()
        }
        return result?.manga.orEmpty()
    }

    private suspend fun searchSources(args: JsonObject): String {
        val query = args.str("query") ?: throw AiToolException("query is required")
        val limit = limit(args, 10).coerceAtMost(50)
        val sourceName = args.str("source_name")
        val sources = if (sourceName != null) {
            listOf(findSource(sourceName) ?: throw AiToolException("Source not found: $sourceName"))
        } else {
            val maxSources = (args.int("max_sources") ?: 8).coerceIn(1, 20)
            sourcesRepository.getEnabledSources().take(maxSources)
        }
        val found = coroutineScope {
            sources.map { source ->
                async { source to withTimeoutOrNull(25_000) { searchOneSource(source, query) }.orEmpty() }
            }.awaitAll()
        }.flatMap { (source, contents) -> contents.map { it.copy(source = source) } }
        return itemsJson(found.take(limit))
    }

    private suspend fun resolveContent(args: JsonObject): Content {
        args.long("content_id")?.let { id ->
            val stored = dataRepository.findContentById(id, withChapters = true)
                ?: runCatchingCancellable { localContentIndex.get(id, withDetails = true)?.manga }.getOrNull()
                ?: throw AiToolException("No library title with content_id $id")
            if (!stored.chapters.isNullOrEmpty()) return stored
            val source = findSource(stored.source.name)
            if (source != null) {
                runCatchingCancellable { repositoryFactory.create(source).getDetails(stored) }
                    .getOrNull()?.let { return it }
            }
            return stored
        }
        val sourceName = args.str("source_name") ?: throw AiToolException("content_id, or source_name + title/url, is required")
        val source = findSource(sourceName)
            ?: throw AiToolException("Source not found: $sourceName. Use list_sources to see exact names.")
        val title = args.str("title")
        val url = args.str("url")
        if (title == null && url == null) throw AiToolException("title or url is required with source_name")
        val searched = if (title != null) searchOneSource(source, title) else emptyList()
        val match = searched.firstOrNull { it.title.equals(title, ignoreCase = true) }
            ?: searched.firstOrNull { url != null && it.url == url }
            ?: searched.firstOrNull()
            ?: url?.let { stubContent(it, title, source) }
            ?: throw AiToolException("No result for '$title' on source $sourceName")
        return repositoryFactory.create(source).getDetails(match)
    }

    private fun stubContent(url: String, title: String?, source: ContentSource): Content = Content(
        id = url.longHashCode(),
        title = title ?: url,
        altTitles = emptySet(),
        url = url,
        publicUrl = url,
        rating = -1f,
        contentRating = null,
        coverUrl = null,
        tags = emptySet(),
        state = null,
        authors = emptySet(),
        source = source,
    )

    private suspend fun addToFavourites(args: JsonObject): String {
        val content = resolveContent(args)
        val categories = favouritesRepository.observeCategories()
        val all = categories.first()
        val defaultId = settings.defaultFavouriteCategoryId
        val categoryId = all.firstOrNull { it.id == defaultId }?.id ?: all.firstOrNull()?.id
            ?: throw AiToolException("No favourite category exists yet. Create one in the Library screen first.")
        favouritesRepository.addToCategory(categoryId, listOf(content))
        return buildJsonObject {
            put("added", true)
            put("content", summaryJson(content))
        }.toString()
    }

    private suspend fun removeFromFavourites(args: JsonObject): String {
        val id = args.long("content_id") ?: args.str("title")?.let { title ->
            favouritesRepository.search(title, SearchKind.TITLE, 5)
                .firstOrNull { it.title.equals(title, ignoreCase = true) }?.id
                ?: favouritesRepository.search(title, SearchKind.TITLE, 5).firstOrNull()?.id
        } ?: throw AiToolException("content_id or a library title is required")
        favouritesRepository.removeFromFavourites(listOf(id))
        return buildJsonObject { put("removed", true); put("content_id", id.toString()) }.toString()
    }

    private suspend fun downloadChapters(args: JsonObject): String {
        val content = resolveContent(args)
        val chapters = content.chapters.orEmpty()
        if (chapters.isEmpty()) throw AiToolException("Title '${content.title}' has no chapters to download")
        val numbers = args.doubleArray("chapter_numbers")
        val ids = args.longArray("chapter_ids")
        val from = args.double("from_number")
        val to = args.double("to_number")
        val selected = chapters.filter { chapter ->
            when {
                ids.isNotEmpty() -> chapter.id in ids
                numbers.isNotEmpty() -> numbers.any { kotlin.math.abs(it - chapter.number.toDouble()) < 0.01 }
                from != null || to != null -> chapter.number.toDouble() >= (from ?: Double.MIN_VALUE) &&
                    chapter.number.toDouble() <= (to ?: Double.MAX_VALUE)
                else -> true
            }
        }.take(100)
        if (selected.isEmpty()) {
            throw AiToolException("No chapters matched the selection for '${content.title}' (available: ${chapters.size})")
        }
        val allowMetered = args.bool("allow_metered_network")
            ?: (settings.allowDownloadOnMeteredNetwork != TriStateOption.DISABLED)
        val task = DownloadTask.createExecutionTask(
            executionMangaId = content.id,
            displayMangaId = content.id,
            isPaused = false,
            isSilent = true,
            executionChapterIds = selected.map { it.id }.toLongArray(),
            executionChapterRefs = selected.map { ExecutionChapterRef.fromChapter(it) },
            destination = null,
            format = null,
            allowMeteredNetwork = allowMetered,
        )
        downloadScheduler.schedule(setOf(content to task))
        return buildJsonObject {
            put("scheduled", true)
            put("title", content.title)
            put("chapters_count", selected.size)
            putJsonArray("chapter_numbers") { selected.forEach { add(it.number.toDouble()) } }
        }.toString()
    }

    private suspend fun listDownloads(): String {
        val works = downloadScheduler.observeWorks()
        val list = works.first()
        val items = list.take(50).map { work ->
            val task = downloadScheduler.getTask(work.id)
            val mangaId = task?.executionMangaId
            buildJsonObject {
                put("work_id", work.id.toString())
                put("state", work.state.name)
                if (mangaId != null) {
                    put("content_id", mangaId.toString())
                    val title = withTimeoutOrNull(2_000) {
                        dataRepository.findContentById(mangaId, withChapters = false)?.title
                    }
                    title?.let { put("title", it) }
                }
                task?.executionChapterIds?.let { put("chapters", it.size) }
                task?.kind?.let { put("kind", it.name) }
            }
        }
        return buildJsonObject {
            put("count", items.size)
            putJsonArray("downloads") { items.forEach { add(it) } }
        }.toString()
    }

    private suspend fun cancelDownloads(args: JsonObject): String {
        val contentId = args.long("content_id")
        if (contentId == null) {
            downloadScheduler.cancelAll()
            return buildJsonObject { put("cancelled", "all") }.toString()
        }
        val works = downloadScheduler.observeWorks().first()
        var cancelled = 0
        for (work in works) {
            if (work.state.isFinished) continue
            val task = downloadScheduler.getTask(work.id) ?: continue
            if (task.executionMangaId == contentId || task.displayMangaId == contentId) {
                downloadScheduler.cancel(work.id)
                cancelled++
            }
        }
        return buildJsonObject { put("cancelled", cancelled); put("content_id", contentId.toString()) }.toString()
    }

    private suspend fun storageInfo(): String {
        suspend fun describe(kind: StorageContentKind, label: String): JsonObject {
            val roots = storageManager.getReadableRoots(kind)
            val configured = when (kind) {
                StorageContentKind.MANGA -> settings.hasMangaStorageConfigured
                StorageContentKind.NOVEL -> settings.hasNovelStorageConfigured
                StorageContentKind.VIDEO -> settings.hasVideoStorageConfigured
            }
            val folderNames = roots.map { root ->
                storageManager.getDirectoryDisplayName(root, isFullPath = false)
            }
            return buildJsonObject {
                put("kind", label)
                put("configured", configured)
                putJsonArray("folders") { folderNames.forEach { add(it) } }
            }
        }
        val manga = describe(StorageContentKind.MANGA, "manga")
        val novel = describe(StorageContentKind.NOVEL, "novel")
        val video = describe(StorageContentKind.VIDEO, "video")
        return buildJsonObject {
            put("manga", manga)
            put("novel", novel)
            put("video", video)
        }.toString()
    }
}
