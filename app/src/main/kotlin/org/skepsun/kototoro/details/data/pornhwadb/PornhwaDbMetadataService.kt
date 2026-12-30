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
            }.getOrNull()?.let { return cache(sanitize(it)) }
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
        }.getOrNull()?.let { cache(sanitize(it)) }
    }

    fun fetchById(id: Int, slugHint: String? = null, readerSeriesId: String? = null): PornhwaDbMetadata? {
        if (apiKey.isNotBlank()) {
            runCatching {
                PornhwaDbApi(client, apiKey).getPornhwa(id, readerSeriesId, slugHint)
            }.getOrNull()?.let { return cache(sanitize(it)) }
        }
        val slug = slugHint ?: return null
        return fetchBySlug(slug, readerSeriesId, slugHint)
    }

    private fun cache(meta: PornhwaDbMetadata): PornhwaDbMetadata {
        PornhwaDbCache.put(meta)
        return meta
    }

    private fun sanitize(meta: PornhwaDbMetadata): PornhwaDbMetadata {
        val topChars = meta.characters
            .filter { !it.name.isBogusCharacterName() }
            .distinctBy { it.name.lowercase() }
        val byName = topChars.associateBy { it.name.lowercase() }
        return meta.copy(
            tags = meta.tags.map { it.trim() }.filter { it.isNotBlank() }.distinctBy { it.lowercase() },
            characters = topChars,
            chapters = meta.chapters.map { scene ->
                scene.copy(
                    tags = scene.tags.map { it.trim() }.filter { it.isNotBlank() }.distinctBy { it.lowercase() },
                    characters = scene.characters
                        .filter { !it.name.isBogusCharacterName() }
                        .distinctBy { it.name.lowercase() }
                        .map { c ->
                            val top = byName[c.name.lowercase()]
                            if (c.imageUrl.isNullOrBlank() && top?.imageUrl != null) c.copy(imageUrl = top.imageUrl) else c
                        },
                )
            },
        )
    }
}
