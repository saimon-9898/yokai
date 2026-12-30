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
            val api = PornhwaDbApi(client, apiKey)
            runCatching {
                api.getPornhwa(slug, readerSeriesId, readerSlug)
            }.getOrNull()?.let { return cache(sanitize(it)) }
            // The derived slug may not be the PornhwaDB slug (alt titles,
            // "(Official)" suffixes, punctuation): resolve via title search
            // and fetch the best match by id before falling back to SSR.
            val query = slug.replace('-', ' ').trim()
            if (query.length >= 2) {
                runCatching {
                    val hit = pickPornhwaSearchHit(api.searchByTitle(query), slug) ?: return@runCatching null
                    if (hit.id > 0) {
                        api.getPornhwa(hit.id, readerSeriesId, readerSlug)
                    } else {
                        api.getPornhwa(hit.slug, readerSeriesId, readerSlug)
                    }
                }.getOrNull()?.let { return cache(sanitize(it)) }
            }
        }
        // SSR fallback (public page). Slug-only URLs 403 on the live site; the
        // canonical form needs the numeric id, discovered below when unknown.
        val ssrUrls = buildList {
            PornhwaReaderUrl.knownPornhwaDbId(slug)?.let { id -> add("https://pornhwadb.com/pornhwa/$id/$slug") }
            add("https://pornhwadb.com/pornhwa/$slug")
            discoverPornhwaId(slug)?.let { id -> add("https://pornhwadb.com/pornhwa/$id/$slug") }
        }
        for (url in ssrUrls) {
            val meta = runCatching {
                val req = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0").build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@runCatching null
                    val html = resp.body?.string().orEmpty()
                    PornhwaDbHtmlParser.parseMetadata(html, url)
                }
            }.getOrNull()
            // Soft-404s redirect to the homepage, whose <title>/og:title parses
            // as a valid-looking but useless "Pornhwa DB" metadata object.
            if (meta != null && meta.isPlausibleForSlug(slug)) return cache(sanitize(meta))
        }
        return null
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

    /**
     * PornhwaReader browse cards carry `data-pornhwa-id` next to the series link;
     * use that to resolve slug -> PornhwaDB numeric id for the SSR fallback.
     * Best-effort: any failure (including Cloudflare) just yields null.
     */
    private fun discoverPornhwaId(slug: String): Int? = runCatching {
        val query = slug.replace('-', ' ')
        val url = "https://pornhwareader.com/browse?q=" + java.net.URLEncoder.encode(query, Charsets.UTF_8.name())
        val req = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0").build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@runCatching null
            val html = resp.body?.string().orEmpty()
            val articleRe = Regex("""(?s)<article[^>]*data-pornhwa-id="(\d+)"[^>]*>(.*?)</article>""")
            for (m in articleRe.findAll(html)) {
                val href = Regex("""href="/series/\d+/([^"?#]+)"""").find(m.groupValues[2])?.groupValues?.get(1)
                if (href.equals(slug, ignoreCase = true)) {
                    return@runCatching m.groupValues[1].toIntOrNull()
                }
            }
            null
        }
    }.getOrNull()

    /**
     * Rejects soft-404/homepage SSR responses: their parsed title is the site
     * name and they carry no scenes/tags/cast for the requested slug.
     */
    private fun PornhwaDbMetadata.isPlausibleForSlug(slug: String): Boolean {
        val normalizedTitle = title.lowercase().replace(Regex("""[^a-z0-9]+"""), " ").trim()
        if (normalizedTitle == "pornhwa db" || normalizedTitle == "pornhwa") return false
        if (chapters.isEmpty() && tags.isEmpty() && characters.isEmpty()) return false
        val slugWords = slug.replace('-', ' ').trim().lowercase().split(" ").filter { it.length > 2 }
        if (slugWords.isEmpty()) return true
        val titleWords = normalizedTitle.split(" ").filter { it.length > 2 }.toSet()
        return slugWords.any { it in titleWords }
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

/**
 * PornhwaDB slug candidates for a title, best first. Local/downloaded titles often carry
 * folder artifacts — a trailing episode number from a `Title_1` duplicate folder, or a
 * leading `18` prefix from the media source's own title — which slugify to non-existent
 * PornhwaDB slugs. Callers try each candidate until one resolves.
 */
internal fun pornhwaSlugCandidates(title: String): List<String> {
    fun slugify(value: String): String = value.lowercase()
        .replace(Regex("""[^a-z0-9\s-]"""), "")
        .trim()
        .replace(Regex("""\s+"""), "-")

    val trimmed = title.trim()
    val stripped = trimmed
        .replace(Regex("""\s+\d+$"""), "")
        .replace(Regex("""^\d{1,3}\s+"""), "")
    return listOf(slugify(trimmed), slugify(stripped))
        .filter { it.length >= 2 }
        .distinct()
}
