package org.skepsun.kototoro.details.data.pornhwadb

object PornhwaReaderUrl {
    private val SERIES_RE = Regex("""https?://(?:www\.)?pornhwareader\.com/series/(\d+)/([^/?#]+)""", RegexOption.IGNORE_CASE)

    // Known PornhwaDB slug -> PornhwaReader series id mapping.
    private val KNOWN_SERIES_IDS = mapOf(
        "secret-class" to "16",
    )

    fun knownReaderSeriesId(slug: String): String? = KNOWN_SERIES_IDS[slug.lowercase()]

    // Known slug -> PornhwaDB numeric id (SSR pages require /pornhwa/<id>/<slug>;
    // slug-only SSR URLs return 403, verified against the live site).
    private val KNOWN_PORNHWA_IDS = mapOf(
        "secret-class" to 191,
    )

    fun knownPornhwaDbId(slug: String): Int? = KNOWN_PORNHWA_IDS[slug.lowercase()]

    fun seriesIdAndSlug(url: String): Pair<String, String>? {
        val m = SERIES_RE.find(url) ?: return null
        return m.groupValues[1] to m.groupValues[2]
    }

    fun chapterTagFilterUrl(seriesUrl: String, tag: String): String? {
        val (id, slug) = seriesIdAndSlug(seriesUrl) ?: return null
        val encoded = java.net.URLEncoder.encode(tag, Charsets.UTF_8.name())
        return "https://pornhwareader.com/series/$id/$slug?tag=$encoded#chapters"
    }

    fun isPornhwaReader(url: String): Boolean = url.contains("pornhwareader.com/series/", ignoreCase = true)

    fun isPornhwaDb(url: String): Boolean = url.contains("pornhwadb.com/pornhwa/", ignoreCase = true)
}
