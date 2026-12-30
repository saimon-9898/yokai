package org.skepsun.kototoro.details.data.pornhwadb

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

class PornhwaDbApi(
    private val client: OkHttpClient,
    private val apiKey: String,
    private val baseUrl: String = "https://pornhwadb.com/api/v1",
) {
    fun getPornhwa(id: Int, readerSeriesId: String? = null, readerSlug: String? = null): PornhwaDbMetadata? =
        getPornhwaByPath("pornhwa/$id", readerSeriesId, readerSlug)

    fun getPornhwa(slug: String, readerSeriesId: String? = null, readerSlug: String? = null): PornhwaDbMetadata? =
        getPornhwaByPath("pornhwa/$slug", readerSeriesId, readerSlug)

    /**
     * Title search (`GET /pornhwa?search=...`). A slug derived from a media
     * source's title often differs from the PornhwaDB slug (alt titles,
     * "(Official)" suffixes, punctuation), so direct slug fetches 404;
     * resolving through search first makes metadata work for those titles.
     */
    fun searchByTitle(query: String): List<PornhwaDbSearchHit> {
        val encoded = java.net.URLEncoder.encode(query, Charsets.UTF_8.name())
        val url = "$baseUrl/pornhwa?search=$encoded"
        val req = Request.Builder()
            .url(url)
            .header("X-API-Key", apiKey)
            .header("Accept", "application/json")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val body = resp.body?.string().orEmpty()
            if (body.isBlank()) return emptyList()
            return parsePornhwaSearchHits(body)
        }
    }

    private fun getPornhwaByPath(path: String, readerSeriesId: String?, readerSlug: String?): PornhwaDbMetadata? {
        val url = "$baseUrl/$path?includes[]=chapters&includes[]=characters"
        val req = Request.Builder()
            .url(url)
            .header("X-API-Key", apiKey)
            .header("Accept", "application/json")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val body = resp.body?.string().orEmpty()
            if (body.isBlank()) return null
            val root = JSONObject(body)
            val data = root.optJSONObject("data") ?: root
            return parseData(data, readerSeriesId, readerSlug)
        }
    }

    private fun parseData(data: JSONObject, readerSeriesId: String?, readerSlug: String?): PornhwaDbMetadata {
        val title = data.optString("title").ifBlank { data.optString("slug") }
        val slug = data.optString("slug")
        val id = data.optInt("id")
        val url = "https://pornhwadb.com/pornhwa/$id/$slug"
        val rating = when {
            data.has("averageRating") && !data.isNull("averageRating") -> data.optDouble("averageRating").takeIf { !it.isNaN() }?.let { String.format("%.2f", it) }
            else -> null
        }
        val tags = (data.optJSONArray("genreTags")?.toStringList() ?: emptyList()) +
            (data.optJSONArray("genres")?.toStringList() ?: emptyList())
        val characters = parseCharactersArray(data.optJSONArray("characters") ?: data.optJSONArray("cast"))
            .filter { !it.name.isBogusCharacterName() }
            .distinctBy { it.name.lowercase() }

        val chapters = data.optJSONArray("chapters")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val chapterNum = listOf("chapterStart", "chapter", "chapterNumber", "number")
                    .firstNotNullOfOrNull { key ->
                        if (o.has(key) && !o.isNull(key)) o.optDouble(key).toFloat().takeIf { !it.isNaN() } else null
                    }
                val sceneName = o.optString("description").trim().ifBlank {
                    o.optString("title").trim()
                }.ifBlank {
                    chapterNum?.let { "Chapter ${if (it % 1f == 0f) it.toInt().toString() else it.toString()}" } ?: return@mapNotNull null
                }
                val sceneTags = (o.optJSONArray("tags")?.toStringList() ?: emptyList()) +
                    (o.optJSONArray("sceneTags")?.toStringList() ?: emptyList())
                val sceneChars = parseCharactersArray(o.optJSONArray("characters") ?: o.optJSONArray("cast"))
                    .filter { !it.name.isBogusCharacterName() }
                    .distinctBy { it.name.lowercase() }
                val typeText = o.optString("type").trim().ifBlank { o.optString("edition").trim() }
                val uncensoredFlag = (o.has("uncensored") && !o.isNull("uncensored") && o.optBoolean("uncensored"))
                val type = when {
                    uncensoredFlag || typeText.equals("uncensored", true) ||
                        sceneTags.any { it.equals("uncensored", true) } || sceneName.contains("uncensored", true) -> "Uncensored"
                    typeText.equals("standard", true) ||
                        sceneTags.any { it.equals("standard", true) } || sceneName.contains("standard", true) -> "Standard"
                    else -> null
                }
                val chapterEnd = if (o.has("chapterEnd") && !o.isNull("chapterEnd")) {
                    o.optDouble("chapterEnd").toFloat().takeIf { !it.isNaN() }
                } else {
                    null
                }
                val rSlug = readerSlug ?: slug
                PornhwaDbChapterScene(
                    name = sceneName,
                    url = if (readerSeriesId != null) {
                        chapterNum?.let { n ->
                            val nStr = if (n % 1f == 0f) n.toInt().toString() else n.toString()
                            "https://pornhwareader.com/series/$readerSeriesId/$rSlug/chapter-$nStr"
                        }
                    } else {
                        // No known reader series id; keep a pornhwadb scene reference.
                        "https://pornhwadb.com/pornhwa/$id/$slug#chapter-${chapterNum?.toInt() ?: o.optInt("id")}"
                    },
                    chapterNumber = chapterNum,
                    type = type,
                    chapterEnd = chapterEnd,
                    tags = sceneTags,
                    characters = sceneChars,
                )
            }
        } ?: emptyList()

        // Enrich chapter character images from the top-level cast when the chapter payload omits them.
        val byName = characters.associateBy { it.name.lowercase() }
        val enrichedChapters = chapters.map { scene ->
            if (scene.characters.all { !it.imageUrl.isNullOrBlank() }) {
                scene
            } else {
                scene.copy(
                    characters = scene.characters.map { c ->
                        val top = byName[c.name.lowercase()]
                        if (c.imageUrl.isNullOrBlank() && top?.imageUrl != null) c.copy(imageUrl = top.imageUrl) else c
                    },
                )
            }
        }

        return PornhwaDbMetadata(
            title = title,
            url = url,
            rating = rating?.let { "$it / 5" },
            tags = tags.distinctBy { it.lowercase() },
            characters = characters,
            chapters = enrichedChapters,
        )
    }

    private fun parseCharactersArray(arr: JSONArray?): List<PornhwaDbCharacter> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val name = o.optString("name").trim()
            if (name.isBlank()) return@mapNotNull null
            val image = listOf("image", "imageUrl", "avatar", "cover")
                .map { o.optString(it) }
                .firstOrNull { it.isNotBlank() }
            PornhwaDbCharacter(
                name = name,
                imageUrl = image,
                url = o.optInt("id").takeIf { it > 0 }?.let { "https://pornhwadb.com/character/$it" },
            )
        }
    }

    private fun JSONArray.toStringList(): List<String> =
        (0 until length()).mapNotNull { i -> optString(i).trim().takeIf { it.isNotBlank() } }
}

/** One row of the PornhwaDB title-search result list. */
data class PornhwaDbSearchHit(
    val id: Int,
    val slug: String,
    val title: String,
)

internal fun parsePornhwaSearchHits(body: String): List<PornhwaDbSearchHit> = runCatching {
    val root = JSONObject(body)
    val arr = root.optJSONArray("data") ?: return emptyList()
    (0 until arr.length()).mapNotNull { i ->
        val o = arr.optJSONObject(i) ?: return@mapNotNull null
        val slug = o.optString("slug").trim()
        if (slug.isBlank()) return@mapNotNull null
        PornhwaDbSearchHit(
            id = o.optInt("id"),
            slug = slug,
            title = o.optString("title").trim().ifBlank { slug },
        )
    }
}.getOrDefault(emptyList())

/**
 * Best match for a derived slug among search hits: exact slug first, then
 * exact normalized title, then the top hit (search ranking is server-side).
 */
internal fun pickPornhwaSearchHit(
    candidates: List<PornhwaDbSearchHit>,
    slug: String,
): PornhwaDbSearchHit? {
    if (candidates.isEmpty()) return null
    candidates.firstOrNull { it.slug.equals(slug, ignoreCase = true) }?.let { return it }
    val wantedTitle = normalizePornhwaTitle(slug.replace('-', ' '))
    return candidates.firstOrNull { normalizePornhwaTitle(it.title) == wantedTitle }
        ?: candidates.firstOrNull()
}

private fun normalizePornhwaTitle(title: String): String =
    title.lowercase().replace(Regex("""[^a-z0-9]+"""), " ").trim().replace(Regex("""\s+"""), " ")
