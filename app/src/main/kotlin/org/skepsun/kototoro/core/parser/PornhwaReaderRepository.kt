package org.skepsun.kototoro.core.parser

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.skepsun.kototoro.core.exceptions.CloudFlareProtectedException
import org.skepsun.kototoro.core.model.PornhwaReaderSource
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentListFilterCapabilities
import org.skepsun.kototoro.parsers.model.ContentListFilterOptions
import org.skepsun.kototoro.parsers.model.ContentPage
import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.InternalParsersApi
import java.util.EnumSet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class PornhwaReaderRepository(
    override val source: ContentSource = PornhwaReaderSource,
    private val client: OkHttpClient = defaultClient(),
) : ContentRepository {

    override val sortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.NEWEST,
        SortOrder.RATING,
        SortOrder.POPULARITY,
        SortOrder.ALPHABETICAL,
    )

    override var defaultSortOrder: SortOrder = SortOrder.UPDATED

    @OptIn(InternalParsersApi::class)
    override val filterCapabilities: ContentListFilterCapabilities = ContentListFilterCapabilities(
        isSearchSupported = true,
        isSearchWithFiltersSupported = true,
    )

    private val headers = Headers.Builder()
        .add("User-Agent", "Mozilla/5.0 (Android 14; Mobile; rv:128.0) Gecko/128.0 Firefox/128.0")
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .add("Accept-Language", "en-US,en;q=0.5")
        .add("Referer", BASE_URL)
        .build()

    override suspend fun getList(offset: Int, order: SortOrder?, filter: ContentListFilter?): List<Content> {
        val page = (offset / PAGE_SIZE) + 1
        val q = filter?.query?.trim().orEmpty()
        val url = buildString {
            append(BASE_URL)
            append("/browse")
            val params = mutableListOf<String>()
            if (q.isNotEmpty()) params += "q=${encode(q)}"
            params += "sort=${sortParam(order ?: defaultSortOrder)}"
            if (page > 1) params += "page=$page"
            if (params.isNotEmpty()) append('?').append(params.joinToString("&"))
        }
        val doc = fetch(url)
        return parseBrowse(doc)
    }

    override suspend fun getDetails(manga: Content): Content {
        val url = manga.publicUrl ?: manga.url.toAbsoluteUrl()
        val doc = fetch(url)
        val title = Regex("""<h1[^>]*id="series-title"[^>]*>(.*?)</h1>""", RegexOption.DOT_MATCHES_ALL)
            .find(doc)?.groupValues?.get(1)?.stripTags()?.trim()?.ifBlank { manga.title } ?: manga.title
        val cover = Regex("""<meta[^>]+property="og:image"[^>]+content="([^"]+)"""")
            .find(doc)?.groupValues?.get(1)?.unescapeHtml()
            ?: Regex("""<div class="series-cover">.*?<img[^>]+src="([^"]+)"""", RegexOption.DOT_MATCHES_ALL)
                .find(doc)?.groupValues?.get(1)?.unescapeHtml()
            ?: manga.coverUrl
        val description = Regex("""<div class="clamp synopsis"[^>]*>.*?<p[^>]*>(.*?)</p>""", RegexOption.DOT_MATCHES_ALL)
            .find(doc)?.groupValues?.get(1)?.stripTags()?.unescapeHtml()?.trim()
            ?: manga.description
        val tags = Regex("""<a class="chip" href="/genres/[^"]+">(.*?)</a>""")
            .findAll(doc).map { it.groupValues[1].stripTags().unescapeHtml().trim() }
            .filter { it.isNotEmpty() }
            .map { org.skepsun.kototoro.parsers.model.ContentTag(it, it.lowercase().replace(' ', '_'), source) }
            .toSet()
        val chapters = parseChapters(doc, manga)
        return manga.copy(
            title = title,
            coverUrl = cover,
            description = description,
            tags = tags.ifEmpty { manga.tags },
            chapters = chapters,
            publicUrl = url,
            source = source,
        )
    }

    override suspend fun getPages(chapter: ContentChapter, nextChapterUrl: String?): List<ContentPage> {
        val url = chapter.url.toAbsoluteUrl()
        val doc = fetch(url)
        val pages = Regex("""<img[^>]+src="(https://media\.pornhwareader\.com/pages/[^"]+)"[^>]*alt="([^"]*)"""")
            .findAll(doc)
            .mapIndexed { i, m ->
                val img = m.groupValues[1].unescapeHtml()
                val alt = m.groupValues[2].unescapeHtml()
                ContentPage(
                    id = (chapter.id + i + 1L),
                    url = img,
                    preview = null,
                    headers = mapOf("Referer" to BASE_URL + "/", "User-Agent" to headers["User-Agent"].orEmpty()),
                    externalSubtitleTracks = emptyList(),
                    playbackLabel = null,
                    playbackQuality = null,
                    source = source,
                )
            }.toList()
        if (pages.isEmpty()) {
            // Fallback: any media.pornhwareader.com page image
            return Regex("""https://media\.pornhwareader\.com/pages/[^\s"']+""")
                .findAll(doc)
                .map { it.value.unescapeHtml() }
                .distinct()
                .mapIndexed { i, img -> ContentPage(id = chapter.id + i + 1L, url = img, preview = null, headers = mapOf("Referer" to BASE_URL + "/", "User-Agent" to headers["User-Agent"].orEmpty()), externalSubtitleTracks = emptyList(), playbackLabel = null, playbackQuality = null, source = source) }
                .toList()
        }
        return pages
    }

    override suspend fun getPageUrl(page: ContentPage): String = page.url

    override suspend fun getFilterOptions(): ContentListFilterOptions = ContentListFilterOptions()

    override suspend fun getRelated(seed: Content): List<Content> = emptyList()

    private fun parseBrowse(doc: String): List<Content> {
        val cardRe = Regex(
            """<li[^>]*data-pornhwa-id="(\d+)"[^>]*>.*?<a href="(/series/(\d+)/([^"]+))"[^>]*>(.*?)</a>.*?</li>""",
            RegexOption.DOT_MATCHES_ALL
        )
        val items = mutableListOf<Content>()
        for (m in cardRe.findAll(doc)) {
            val url = m.groupValues[2]
            val id = m.groupValues[3].toLongOrNull() ?: continue
            val slug = m.groupValues[4]
            val title = m.groupValues[5].stripTags().unescapeHtml().trim().ifBlank { slug.replace('-', ' ') }
            val block = m.value
            val cover = Regex("""<img[^>]+src="([^"]+)"[^>]*""", RegexOption.DOT_MATCHES_ALL)
                .find(block)?.groupValues?.get(1)?.unescapeHtml()
            items += Content(
                id = sourceStableId(id),
                title = title,
                altTitles = emptySet(),
                url = url,
                publicUrl = BASE_URL + url,
                rating = RATING_UNKNOWN,
                contentRating = null,
                coverUrl = cover,
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                largeCoverUrl = cover,
                description = null,
                chapters = null,
                source = source,
            )
        }
        if (items.isNotEmpty()) return items
        // Fallback: simpler link parse
        val linkRe = Regex("""<h3 class="cover-title"><a href="(/series/(\d+)/([^"]+))">(.*?)</a></h3>""", RegexOption.DOT_MATCHES_ALL)
        for (m in linkRe.findAll(doc)) {
            val url = m.groupValues[1]
            val id = m.groupValues[2].toLongOrNull() ?: continue
            val title = m.groupValues[4].stripTags().unescapeHtml().trim()
            if (title.isBlank()) continue
            items += Content(
                id = sourceStableId(id),
                title = title,
                altTitles = emptySet(),
                url = url,
                publicUrl = BASE_URL + url,
                rating = RATING_UNKNOWN,
                contentRating = null,
                coverUrl = null,
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                largeCoverUrl = null,
                description = null,
                chapters = null,
                source = source,
            )
        }
        return items
    }

    private fun parseChapters(doc: String, manga: Content): List<ContentChapter> {
        val chapterRe = Regex("""<a[^>]+href="(/series/[^"]+/chapter-([^"/?#]+))"[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
        val seen = LinkedHashSet<String>()
        val list = mutableListOf<ContentChapter>()
        for (m in chapterRe.findAll(doc)) {
            val href = m.groupValues[1]
            if (!seen.add(href)) continue
            val numRaw = m.groupValues[2]
            val num = numRaw.toFloatOrNull() ?: continue
            val text = m.groupValues[3].stripTags().unescapeHtml().replace(Regex("""\s+"""), " ").trim()
            val name = text.lineSequence().firstOrNull()?.trim()?.takeIf { it.isNotBlank() } ?: "Chapter $numRaw"
            val isUncensored = text.contains("uncensored", true)
            list += ContentChapter(
                id = sourceStableId((manga.id.toString() + href).hashCode().toLong()),
                title = name,
                number = num,
                volume = 0,
                url = href,
                scanlator = if (isUncensored) "Uncensored" else null,
                uploadDate = 0L,
                branch = null,
                source = source,
            )
        }
        // Site shows newest first; app expects ascending-ish is ok but keep stable.
        return list.distinctBy { it.url }.sortedBy { it.number }
    }

    private suspend fun fetch(url: String): String = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(url)
            .headers(headers)
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (isCloudflare(resp.code, body)) {
                throw CloudFlareProtectedException(
                    url = url,
                    source = source,
                    headers = resp.headers,
                )
            }
            if (!resp.isSuccessful) {
                error("HTTP ${resp.code} for $url")
            }
            body
        }
    }

    private fun isCloudflare(code: Int, body: String): Boolean {
        if (code == 403 || code == 503) {
            val b = body.lowercase()
            if (b.contains("just a moment") || b.contains("cloudflare") || b.contains("cf-chl") || b.contains("challenge-platform")) return true
        }
        val b = body.lowercase()
        return b.contains("<title>just a moment") || b.contains("cf-browser-verification")
    }

    private fun sortParam(order: SortOrder): String = when (order) {
        SortOrder.UPDATED -> "latest"
        SortOrder.NEWEST -> "added"
        SortOrder.RATING -> "rating"
        SortOrder.POPULARITY -> "trending"
        SortOrder.ALPHABETICAL -> "title"
        else -> "latest"
    }

    private fun String.toAbsoluteUrl(): String = when {
        startsWith("http://") || startsWith("https://") -> this
        startsWith("/") -> BASE_URL + this
        else -> "$BASE_URL/$this"
    }

    private fun sourceStableId(raw: Long): Long {
        // Keep IDs positive and stable within this source.
        val v = raw and Long.MAX_VALUE
        return if (v == 0L) 1L else v
    }

    private fun String.stripTags(): String = replace(Regex("""<[^>]+>"""), "")
    private fun String.unescapeHtml(): String = this
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&#x27;", "'")

    private fun encode(s: String): String = java.net.URLEncoder.encode(s, Charsets.UTF_8.name())

    companion object {
        private const val BASE_URL = "https://pornhwareader.com"
        private const val PAGE_SIZE = 24
        private const val RATING_UNKNOWN = -1f

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val cookie = runCatching {
                    android.webkit.CookieManager.getInstance().getCookie(req.url.toString())
                }.getOrNull()
                val b = req.newBuilder()
                if (!cookie.isNullOrBlank()) b.header("Cookie", cookie)
                chain.proceed(b.build())
            }
            .build()
    }
}
