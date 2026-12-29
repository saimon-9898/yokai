package org.skepsun.kototoro.details.data.pornhwadb

import okhttp3.OkHttpClient
import okhttp3.Request
import org.skepsun.kototoro.BuildConfig

class PornhwaDbMetadataService(
    private val client: OkHttpClient,
) {
    private val apiKey: String = BuildConfig.PORNHWADB_API_KEY

    fun fetchBySlug(slug: String, readerSeriesId: String? = null, readerSlug: String? = null): PornhwaDbMetadata? {
        // Prefer API when key is available.
        if (apiKey.isNotBlank()) {
            runCatching {
                PornhwaDbApi(client, apiKey).getPornhwa(slug, readerSeriesId, readerSlug)
            }.getOrNull()?.let { return it }
        }
        // SSR fallback (public page).
        return runCatching {
            val url = "https://pornhwadb.com/pornhwa/$slug"
            val req = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0").build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                val html = resp.body?.string().orEmpty()
                PornhwaDbHtmlParser.parseMetadata(html, url)
            }
        }.getOrNull()
    }

    fun fetchById(id: Int, slugHint: String? = null, readerSeriesId: String? = null): PornhwaDbMetadata? {
        if (apiKey.isNotBlank()) {
            runCatching {
                PornhwaDbApi(client, apiKey).getPornhwa(id, readerSeriesId, slugHint)
            }.getOrNull()?.let { return it }
        }
        val slug = slugHint ?: return null
        return fetchBySlug(slug, readerSeriesId, slugHint)
    }
}
