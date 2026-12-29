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
        val tags = data.optJSONArray("genreTags")?.toStringList() ?: emptyList()
        val characters = data.optJSONArray("characters")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val name = o.optString("name").trim()
                if (name.isBlank()) return@mapNotNull null
                PornhwaDbCharacter(
                    name = name,
                    imageUrl = o.optString("image").takeIf { it.isNotBlank() },
                    url = o.optInt("id").takeIf { it > 0 }?.let { "https://pornhwadb.com/character/$it" },
                )
            }
        } ?: emptyList()

        val chapters = data.optJSONArray("chapters")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val chapterNum = when {
                    o.has("chapterStart") && !o.isNull("chapterStart") -> o.optDouble("chapterStart").toFloat()
                    else -> null
                }
                val sceneName = o.optString("description").trim().ifBlank {
                    chapterNum?.let { "Chapter ${if (it % 1f == 0f) it.toInt().toString() else it.toString()}" } ?: return@mapNotNull null
                }
                val sceneTags = o.optJSONArray("tags")?.toStringList() ?: emptyList()
                val sceneChars = o.optJSONArray("characters")?.let { ca ->
                    (0 until ca.length()).mapNotNull { j ->
                        val co = ca.optJSONObject(j) ?: return@mapNotNull null
                        val cn = co.optString("name").trim()
                        if (cn.isBlank()) return@mapNotNull null
                        PornhwaDbCharacter(
                            name = cn,
                            imageUrl = co.optString("image").takeIf { it.isNotBlank() },
                            url = co.optInt("id").takeIf { it > 0 }?.let { "https://pornhwadb.com/character/$it" },
                        )
                    }
                } ?: emptyList()
                val type = when {
                    sceneTags.any { it.equals("uncensored", true) } || sceneName.contains("uncensored", true) -> "Uncensored"
                    sceneTags.any { it.equals("standard", true) } || sceneName.contains("standard", true) -> "Standard"
                    else -> null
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
                    tags = sceneTags,
                    characters = sceneChars,
                )
            }
        } ?: emptyList()

        return PornhwaDbMetadata(
            title = title,
            url = url,
            rating = rating?.let { "$it / 5" },
            tags = tags,
            characters = characters,
            chapters = chapters,
        )
    }

    private fun JSONArray.toStringList(): List<String> =
        (0 until length()).mapNotNull { i -> optString(i).trim().takeIf { it.isNotBlank() } }
}
