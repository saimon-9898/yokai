package org.skepsun.kototoro.local.data

import android.content.Context
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.skepsun.kototoro.core.model.LinkedPhoneSource
import org.skepsun.kototoro.core.model.LinkedPhoneVideoSource
import org.skepsun.kototoro.core.model.getContentType
import org.skepsun.kototoro.core.parser.ContentRepository
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentListFilterCapabilities
import org.skepsun.kototoro.parsers.model.ContentListFilterOptions
import org.skepsun.kototoro.parsers.model.ContentPage
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.util.runCatchingCancellable
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

data class LinkedPhoneEndpoint(
    val deviceName: String,
    val host: String,
    val port: Int,
    val token: String,
) {
    val baseUrl: String get() = "http://$host:$port"
    val key: String get() = "$host:$port"
}

/** Reads file-server manifests stored by the LAN pairing trust store (app-private). */
object LinkedPhoneManifestStore {

    fun loadEndpoints(context: Context): List<LinkedPhoneEndpoint> {
        val dir = File(context.noBackupFilesDir, "lan-trust")
        val files = dir.listFiles()?.filter {
            it.isFile && it.name.startsWith("manifest-") && it.name.endsWith(".json")
        } ?: return emptyList()
        val endpoints = ArrayList<LinkedPhoneEndpoint>()
        for (file in files) {
            val endpoint = runCatching {
                val json = JSONObject(file.readText())
                val host = json.optString("host")
                val port = json.optInt("port", 0)
                val token = json.optString("token")
                if (host.isBlank() || port !in 1..65535 || token.isBlank()) return@runCatching null
                LinkedPhoneEndpoint(
                    deviceName = json.optString("deviceName", "Linked phone").ifBlank { "Linked phone" },
                    host = host,
                    port = port,
                    token = token,
                )
            }.getOrNull() ?: continue
            endpoints += endpoint
        }
        return endpoints.distinctBy { it.key }
    }
}

/**
 * Virtual source backed by a linked phone (same-APK TV link). Items are not stored locally:
 * details, chapters and page images are streamed from the phone over LAN HTTP on demand, so
 * the reader/TV shows the phone's downloads while both devices share the same Wi-Fi.
 */
@Singleton
class LinkedPhoneRepository @Inject constructor(
    @ApplicationContext private val context: Context,
) : ContentRepository {

    override val source = LinkedPhoneSource

    private fun linkedSourceFor(upstreamSourceName: String?): org.skepsun.kototoro.parsers.model.ContentSource {
        val upstream = upstreamSourceName?.let { org.skepsun.kototoro.core.model.ContentSource(it, null) }
        return if (upstream?.getContentType() == ContentType.VIDEO) LinkedPhoneVideoSource else LinkedPhoneSource
    }

    override val sortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.ALPHABETICAL,
        SortOrder.NEWEST,
        SortOrder.UPDATED,
    )

    private var storedDefaultSortOrder: SortOrder = SortOrder.UPDATED

    override var defaultSortOrder: SortOrder
        get() = storedDefaultSortOrder
        set(value) {
            storedDefaultSortOrder = value
        }

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isMultipleTagsSupported = false,
            isTagsExclusionSupported = false,
            isSearchSupported = true,
            isSearchWithFiltersSupported = false,
        )

    private val manifestCache = ConcurrentHashMap<String, Pair<Long, List<Content>>>()

    override suspend fun getList(
        offset: Int,
        order: SortOrder?,
        filter: ContentListFilter?,
    ): List<Content> {
        val endpoints = withContext(Dispatchers.IO) { LinkedPhoneManifestStore.loadEndpoints(context) }
        val all = ArrayList<Content>()
        for (endpoint in endpoints) {
            val cached = manifestCache[endpoint.key]
            val items = if (cached != null && System.currentTimeMillis() - cached.first < MANIFEST_CACHE_MS) {
                cached.second
            } else {
                val fetched = runCatchingCancellable { fetchManifest(endpoint) }.getOrDefault(emptyList())
                if (fetched.isNotEmpty()) manifestCache[endpoint.key] = System.currentTimeMillis() to fetched
                fetched
            }
            all += items
        }
        val query = filter?.query
        val filtered = if (query.isNullOrBlank()) {
            all
        } else {
            all.filter { it.title.contains(query, ignoreCase = true) }
        }
        val sorted = when (order) {
            SortOrder.ALPHABETICAL, SortOrder.ALPHABETICAL_DESC ->
                filtered.sortedBy { it.title.lowercase() }
            else -> filtered
        }
        val from = offset.coerceAtLeast(0)
        if (from >= sorted.size) return emptyList()
        return sorted.subList(from, minOf(from + PAGE_SIZE, sorted.size))
    }

    override suspend fun getDetails(manga: Content): Content {
        val (endpoint, upstreamId) = resolveEndpoint(manga.sourceData, manga.url)
        val json = fetchText("${endpoint.baseUrl}/v1/manga/$upstreamId?token=${endpoint.token}")
        val obj = JSONObject(json)
        val chaptersJson = obj.optJSONArray("chapters") ?: JSONArray()
        val itemSource = manga.source
        val chapters = ArrayList<ContentChapter>(chaptersJson.length())
        for (i in 0 until chaptersJson.length()) {
            val ch = chaptersJson.optJSONObject(i) ?: continue
            val chapterId = ch.optLong("id", 0L)
            chapters += ContentChapter(
                id = chapterId,
                title = ch.optString("title").takeIf { it.isNotEmpty() },
                number = ch.optDouble("number", 0.0).toFloat(),
                volume = ch.optInt("volume", 0),
                url = "linkedphone://${endpoint.key}/$upstreamId/$chapterId",
                scanlator = ch.optString("scanlator").takeIf { it.isNotEmpty() },
                uploadDate = ch.optLong("uploadDate", 0L),
                branch = ch.optString("branch").takeIf { it.isNotEmpty() },
                source = itemSource,
            )
        }
        val coverUrl = "${endpoint.baseUrl}/v1/cover/$upstreamId?token=${endpoint.token}"
        return manga.copy(
            coverUrl = coverUrl,
            largeCoverUrl = coverUrl,
            chapters = chapters,
            description = manga.description ?: "Streamed from ${endpoint.deviceName} over Wi-Fi",
        )
    }

    override suspend fun getPages(chapter: ContentChapter, nextChapterUrl: String?): List<ContentPage> {
        val uri = Uri.parse(chapter.url)
        val host = uri.host ?: throw IllegalArgumentException("Linked chapter has no host")
        val port = if (uri.port > 0) uri.port else 80
        val segments = uri.pathSegments
        val mangaId = segments.getOrNull(0)?.toLongOrNull()
            ?: throw IllegalArgumentException("Linked chapter has no manga id")
        val chapterId = segments.getOrNull(1)?.toLongOrNull()
            ?: throw IllegalArgumentException("Linked chapter has no chapter id")
        val endpoints = withContext(Dispatchers.IO) { LinkedPhoneManifestStore.loadEndpoints(context) }
        val endpoint = endpoints.firstOrNull { it.host == host && it.port == port }
            ?: throw IllegalStateException("Linked phone $host:$port is not paired")
        val pages = runCatchingCancellable {
            fetchChapterPages(endpoint, mangaId, chapterId, chapter.source)
        }.getOrDefault(emptyList())
        if (pages.isNotEmpty()) return pages
        return listOf(
            ContentPage(
                id = 0L,
                url = "${endpoint.baseUrl}/v1/page/$mangaId/$chapterId/0?token=${endpoint.token}",
                preview = null,
                source = source,
            ),
        )
    }

    override suspend fun getPageUrl(page: ContentPage): String = page.url

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        return ContentListFilterOptions(
            availableTags = emptySet(),
            availableContentRating = emptySet(),
            availableContentTypes = EnumSet.of(ContentType.MANGA, ContentType.VIDEO),
        )
    }

    override suspend fun getRelated(seed: Content): List<Content> = emptyList()

    override fun isSlowdownEnabled(): Boolean = false

    private suspend fun fetchManifest(endpoint: LinkedPhoneEndpoint): List<Content> {
        val text = fetchText("${endpoint.baseUrl}/v1/manifest?token=${endpoint.token}")
        val arr = JSONArray(text)
        val result = ArrayList<Content>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val upstreamId = item.optLong("id", 0L)
            val title = item.optString("title")
            if (title.isBlank()) continue
            val url = "linkedphone://${endpoint.key}/$upstreamId"
            val coverUrl = "${endpoint.baseUrl}/v1/cover/$upstreamId?token=${endpoint.token}"
            val upstreamSource = item.optString("source")
            val itemSource = linkedSourceFor(upstreamSource)
            val sourceData = JSONObject()
                .put("host", endpoint.host)
                .put("port", endpoint.port)
                .put("token", endpoint.token)
                .put("deviceName", endpoint.deviceName)
                .put("upstreamId", upstreamId)
                .put("upstreamSource", upstreamSource)
                .toString()
            result += Content(
                id = syntheticId(endpoint, upstreamId),
                title = title,
                altTitles = emptySet(),
                url = url,
                publicUrl = url,
                rating = -1f,
                contentRating = if (item.optBoolean("nsfw", false)) ContentRating.ADULT else null,
                coverUrl = coverUrl,
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                largeCoverUrl = coverUrl,
                description = "Phone download from ${endpoint.deviceName}",
                chapters = null,
                source = itemSource,
                sourceData = sourceData,
            )
        }
        return result
    }

    private suspend fun fetchChapterPages(
        endpoint: LinkedPhoneEndpoint,
        mangaId: Long,
        chapterId: Long,
        source: org.skepsun.kototoro.parsers.model.ContentSource,
    ): List<ContentPage> {
        val text = fetchText(
            "${endpoint.baseUrl}/v1/chapter-pages/$mangaId/$chapterId?token=${endpoint.token}",
        )
        val pages = ArrayList<ContentPage>()
        val rootArray = when {
            text.trimStart().startsWith("[") -> JSONArray(text)
            else -> JSONObject(text).optJSONArray("pages")
        } ?: return emptyList()
        for (i in 0 until rootArray.length()) {
            val entry = rootArray.opt(i) ?: continue
            when (entry) {
                is String -> pages += ContentPage(
                    id = pages.size.toLong(),
                    url = entry,
                    preview = null,
                    source = source,
                )
                is JSONObject -> {
                    val url = entry.optString("url")
                    if (url.isBlank()) continue
                    pages += ContentPage(
                        id = entry.optLong("index", pages.size.toLong()),
                        url = url,
                        preview = entry.optString("preview").takeIf { it.isNotEmpty() },
                        source = source,
                    )
                }
            }
        }
        return pages
    }

    private suspend fun resolveEndpoint(sourceData: String?, contentUrl: String): Pair<LinkedPhoneEndpoint, Long> {
        if (!sourceData.isNullOrBlank()) {
            val resolved = runCatching {
                val json = JSONObject(sourceData)
                val upstreamId = json.optLong("upstreamId", 0L)
                val endpoint = LinkedPhoneEndpoint(
                    deviceName = json.optString("deviceName", "Linked phone"),
                    host = json.optString("host"),
                    port = json.optInt("port", 0),
                    token = json.optString("token"),
                )
                if (endpoint.host.isNotBlank() && endpoint.port in 1..65535 && endpoint.token.isNotBlank()) {
                    endpoint to upstreamId
                } else {
                    null
                }
            }.getOrNull()
            if (resolved != null) return resolved
        }
        val uri = Uri.parse(contentUrl)
        val host = uri.host ?: throw IllegalArgumentException("Linked content has no host")
        val port = if (uri.port > 0) uri.port else 80
        val upstreamId = uri.pathSegments.firstOrNull()?.toLongOrNull() ?: 0L
        val endpoints = withContext(Dispatchers.IO) { LinkedPhoneManifestStore.loadEndpoints(context) }
        val endpoint = endpoints.firstOrNull { it.host == host && it.port == port }
            ?: throw IllegalStateException("Linked phone $host:$port is not paired")
        return endpoint to upstreamId
    }

    private suspend fun fetchText(url: String): String = withContext(Dispatchers.IO) {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 4000
            readTimeout = 6000
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IOException("Linked phone request failed: HTTP $code")
            connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun syntheticId(endpoint: LinkedPhoneEndpoint, upstreamId: Long): Long {
        val hash = "${endpoint.key}/$upstreamId".hashCode().toLong() and 0x7fffffffL
        return -(if (hash == 0L) 1L else hash)
    }

    private companion object {
        const val PAGE_SIZE = 128
        const val MANIFEST_CACHE_MS = 30_000L
    }
}
