package org.skepsun.kototoro.core.parser

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import org.skepsun.kototoro.core.exceptions.CloudFlareProtectedException
import org.skepsun.kototoro.core.model.Hentai2ReadSource
import org.skepsun.kototoro.parsers.InternalParsersApi
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentListFilterCapabilities
import org.skepsun.kototoro.parsers.model.ContentListFilterOptions
import org.skepsun.kototoro.parsers.model.ContentPage
import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.SortOrder
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale

/**
 * Built-in Hentai2Read source, verified against the current hentai2read.com layout:
 * - Browse: /browse (+ sort paths /browse/newest, /most-viewed, /alphabetical)
 * - Search: /search?q=<query>&page=<n> (40 cards per page)
 * - Series: /doujinshi/<id>-<slug>; chapter list is embedded JSON
 *   ("id":..,"number":"..","title":"..","url":"/reader/<slug>/<cid>/page-1","date":"..")
 * - Reader: /reader/<slug>/<chapterId>/page-1 embeds `"images":[...]` full-size CDN urls.
 * The legacy Mihon extension targeted the pre-redesign structure and returns nothing.
 */
class Hentai2ReadRepository(
    override val source: ContentSource = Hentai2ReadSource,
    private val client: OkHttpClient = defaultClient(),
) : ContentRepository {

    override val sortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.NEWEST,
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
        val query = filter?.query?.trim().orEmpty()
            .ifBlank { filter?.tags?.firstOrNull()?.title.orEmpty() }
        if (query.isNotEmpty()) {
            val page = (offset / SEARCH_PAGE_SIZE) + 1
            val doc = fetch("$BASE_URL/search?q=${encode(query)}&page=$page")
            return parseCards(doc)
        }
        // Browse SSR has no working ?page= parameter (verified: ignored); only the
        // first page is returned and paging stops instead of looping duplicates.
        if (offset > 0) return emptyList()
        val path = when (order ?: defaultSortOrder) {
            SortOrder.NEWEST -> "/browse/newest"
            SortOrder.POPULARITY -> "/browse/most-viewed"
            SortOrder.ALPHABETICAL -> "/browse/alphabetical"
            else -> "/browse/doujinshi"
        }
        val doc = fetch(BASE_URL + path)
        return parseCards(doc)
    }

    override suspend fun getDetails(manga: Content): Content {
        val url = (manga.publicUrl ?: manga.url).toAbsoluteUrl()
        val doc = fetch(url)
        val title = Regex("""<h1[^>]*>(.*?)</h1>""", RegexOption.DOT_MATCHES_ALL)
            .find(doc)?.groupValues?.get(1)?.stripTags()?.unescapeHtml()?.trim()
            ?.takeIf { it.isNotBlank() } ?: manga.title
        val cover = Regex("""property="og:image"[^>]*content="([^"]+)"""")
            .find(doc)?.groupValues?.get(1)?.unescapeHtml()
            ?: manga.coverUrl
        val description = Regex("""property="og:description"[^>]*content="([^"]+)"""")
            .find(doc)?.groupValues?.get(1)?.unescapeHtml()
            ?: manga.description
        val tags = linkedSetOf<ContentTag>()
        Regex("""<a[^>]+href="/(?:category|content)/[^"]+"[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(doc)
            .map { it.groupValues[1].stripTags().unescapeHtml().trim() }
            .filter { it.isNotBlank() && !it.startsWith("More like") }
            .forEach { tags += ContentTag(it, it.lowercase().replace(' ', '_'), source) }
        val authors = Regex("""<a[^>]+href="/artist/[^"]+"[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(doc)
            .map { it.groupValues[1].stripTags().unescapeHtml().trim() }
            .filter { it.isNotBlank() }
            .toSet()
        val chapters = parseChapters(doc, manga)
        return manga.copy(
            title = title,
            coverUrl = cover,
            largeCoverUrl = cover,
            description = description,
            tags = tags.ifEmpty { manga.tags },
            authors = authors.ifEmpty { manga.authors },
            chapters = chapters,
            publicUrl = url,
            source = source,
        )
    }

    override suspend fun getPages(chapter: ContentChapter, nextChapterUrl: String?): List<ContentPage> {
        val url = chapter.url.toAbsoluteUrl()
        val doc = fetch(url)
        val images = Regex(""""images":\[(.*?)\]""", RegexOption.DOT_MATCHES_ALL)
            .find(doc)?.groupValues?.get(1)
            ?.let { block ->
                Regex("""https:\\/\\/hentaicdn\.com\\/[^"]+""").findAll(block)
                    .map { it.value.replace("\\/", "/") }
                    .toList()
            }
            .orEmpty()
            .ifEmpty {
                Regex("""<img[^>]+src="(https://hentaicdn\.com/hentai/\d+/\d+/ccdn\d+\.jpg)"[^>]*>""")
                    .findAll(doc)
                    .map { it.groupValues[1] }
                    .toList()
            }
        val pageHeaders = mapOf(
            "Referer" to "$BASE_URL/",
            "User-Agent" to headers["User-Agent"].orEmpty(),
        )
        return images.distinct().mapIndexed { i, img ->
            ContentPage(
                id = chapter.id + i + 1L,
                url = img,
                preview = null,
                headers = pageHeaders,
                externalSubtitleTracks = emptyList(),
                playbackLabel = null,
                playbackQuality = null,
                source = source,
            )
        }
    }

    override suspend fun getPageUrl(page: ContentPage): String = page.url

    override suspend fun getFilterOptions(): ContentListFilterOptions = ContentListFilterOptions()

    override suspend fun getRelated(seed: Content): List<Content> = emptyList()

    private fun parseCards(doc: String): List<Content> {
        // Cards mix /doujinshi/, /imageset/ and /video/ links; keep doujinshi (manga) only.
        // The cover <img> follows the anchor, so associate each href with the next image.
        val best = LinkedHashMap<Long, Content>()
        val hrefRe = Regex("""href="(/doujinshi/(\d+)-[^"]+)"""")
        for (m in hrefRe.findAll(doc)) {
            val href = m.groupValues[1]
            val id = m.groupValues[2].toLongOrNull() ?: continue
            val window = doc.substring(m.range.first, minOf(doc.length, m.range.first + 2500))
            val img = Regex("""<img[^>]+src="([^"]+)"[^>]*alt="([^"]*)"""").find(window)
            val title = img?.groupValues?.get(2)?.unescapeHtml()?.trim()?.takeIf { it.isNotBlank() }
                ?: href.substringAfterLast('/').substringAfter('-').replace('-', ' ')
            val cover = img?.groupValues?.get(1)?.unescapeHtml()
            val existing = best[id]
            if (existing == null || (existing.coverUrl.isNullOrBlank() && cover != null)) {
                best[id] = Content(
                    id = sourceStableId(id),
                    title = title,
                    altTitles = emptySet(),
                    url = href,
                    publicUrl = BASE_URL + href,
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
        }
        return best.values.toList()
    }

    private fun parseChapters(doc: String, manga: Content): List<ContentChapter> {
        val jsonRe = Regex(
            """"id":(\d+),"number":"([^"]*)","title":"([^"]*)","url":"([^"]*reader[^"]*)","date":"([^"]*)"""",
        )
        val list = ArrayList<ContentChapter>()
        val seen = HashSet<String>()
        for (m in jsonRe.findAll(doc)) {
            val cid = m.groupValues[1]
            val numRaw = m.groupValues[2]
            val num = numRaw.toFloatOrNull() ?: continue
            val href = m.groupValues[4].replace("\\/", "/")
            if (!seen.add(href)) continue
            val title = m.groupValues[3].unescapeHtml().trim()
                .ifBlank { "Chapter $numRaw" }
            list += ContentChapter(
                id = sourceStableId((manga.id.toString() + cid).hashCode().toLong() + cid.toLongOrNull().hashCode()),
                title = title,
                number = num,
                volume = 0,
                url = href,
                scanlator = null,
                uploadDate = parseDate(m.groupValues[5]),
                branch = null,
                source = source,
            )
        }
        if (list.isNotEmpty()) {
            return list.distinctBy { it.url }.sortedBy { it.number }
        }
        // Fallback: preview chapter buttons href="...?pages=<cid>#preview" with aria-label titles.
        val fallbackRe = Regex(
            """aria-label="Preview pages of [^"]*?\s(\d+(?:\.\d+)?)[^"]*"[^>]*href="(/doujinshi/[^"]*\?pages=\d+[^"]*)" """.trim(),
        )
        for (m in fallbackRe.findAll(doc)) {
            val num = m.groupValues[1].toFloatOrNull() ?: continue
            val href = m.groupValues[2]
            list += ContentChapter(
                id = sourceStableId((manga.id.toString() + href).hashCode().toLong()),
                title = "Chapter ${m.groupValues[1]}",
                number = num,
                volume = 0,
                url = href,
                scanlator = null,
                uploadDate = 0L,
                branch = null,
                source = source,
            )
        }
        return list.distinctBy { it.url }.sortedBy { it.number }
    }

    private fun parseDate(raw: String): Long = runCatching {
        SimpleDateFormat("MMM d, yyyy", Locale.US).parse(raw.trim())?.time ?: 0L
    }.getOrDefault(0L)

    private suspend fun fetch(url: String): String = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(url)
            .headers(headers)
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (isCloudflare(resp.code, body)) {
                throw CloudFlareProtectedException(url = url, source = source, headers = resp.headers)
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
            if (b.contains("just a moment") || b.contains("cf-chl") || b.contains("challenge-platform")) return true
        }
        val b = body.lowercase()
        return b.contains("<title>just a moment") || b.contains("cf-browser-verification")
    }

    private fun String.toAbsoluteUrl(): String = when {
        startsWith("http://") || startsWith("https://") -> this
        startsWith("/") -> BASE_URL + this
        else -> "$BASE_URL/$this"
    }

    private fun sourceStableId(raw: Long): Long {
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
        .replace("\\/", "/")

    private fun encode(s: String): String = java.net.URLEncoder.encode(s, Charsets.UTF_8.name())

    companion object {
        private const val BASE_URL = "https://hentai2read.com"
        private const val SEARCH_PAGE_SIZE = 40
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
