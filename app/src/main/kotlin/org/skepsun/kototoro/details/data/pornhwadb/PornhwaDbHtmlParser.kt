package org.skepsun.kototoro.details.data.pornhwadb

import java.net.URI

object PornhwaDbHtmlParser {

    fun parseMetadata(html: String, pageUrl: String): PornhwaDbMetadata? {
        val title = Regex("""<h1[^>]*>(.*?)</h1>""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)?.cleanText()
            ?.ifBlank { null }
            ?: Regex("""property="og:title"[^>]*content="([^"]+)"""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.get(1)?.cleanText()
            ?: return null

        val rating = Regex("""([\d.]+)\s*/\s*5""").find(html)?.groupValues?.get(1)
            ?: Regex(""""ratingValue"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.get(1)

        val tags = linkedSetOf<String>()
        Regex("""/tags?/[^"]*"[^>]*>([^<]+)<""", RegexOption.IGNORE_CASE).findAll(html).forEach {
            val t = it.groupValues[1].cleanText()
            if (t.isNotBlank() && t.length < 60) tags += t
        }
        // Genre chips on PornhwaDB/PornhwaReader series pages: /genres/<slug>
        Regex("""href="/genres/[^"]+"[^>]*>([^<]+)<""", RegexOption.IGNORE_CASE).findAll(html).forEach {
            val t = it.groupValues[1].cleanText()
            if (t.isNotBlank() && t.length < 60) tags += t
        }
        if (tags.isEmpty()) {
            Regex("""name="keywords"[^>]*content="([^"]+)"""", RegexOption.IGNORE_CASE).find(html)?.let { m ->
                m.groupValues[1].split(',').map { it.cleanText() }.filter { it.isNotBlank() }.forEach { tags += it }
            }
        }

        val characters = sanitizeCharacters(parseCharacters(html))
        val chapters = parseChapters(html, pageUrl)

        return PornhwaDbMetadata(
            title = title,
            url = pageUrl,
            rating = rating,
            tags = tags.toList(),
            characters = characters,
            chapters = chapters,
        )
    }

    fun sanitizeCharacters(characters: List<PornhwaDbCharacter>): List<PornhwaDbCharacter> {
        val seen = LinkedHashMap<String, PornhwaDbCharacter>()
        for (c in characters) {
            val name = c.name.trim()
            if (name.isBogusCharacterName() || name.length >= 80) continue
            // A real character tile has an image (or a slug URL); a bare heading/link does not.
            val href = c.url.orEmpty()
            val segments = href.substringBefore('?').substringBefore('#').split('/').filter { it.isNotBlank() }
            val hasSlug = segments.zipWithNext().any { (a, _) -> a.equals("characters", true) || a.equals("character", true) }
            if (c.imageUrl.isNullOrBlank() && !hasSlug && !href.contains("/characters/", ignoreCase = true)) continue
            val key = name.lowercase()
            val existing = seen[key]
            if (existing == null || (existing.imageUrl.isNullOrBlank() && !c.imageUrl.isNullOrBlank())) {
                seen[key] = c.copy(name = name)
            }
        }
        return seen.values.toList()
    }

    private fun parseCharacters(html: String): List<PornhwaDbCharacter> {
        val out = ArrayList<PornhwaDbCharacter>()
        // PornhwaDB/PornhwaReader cast strip: <ul class="cast-strip"> <li> img + <h3><a ...>Name</a>
        val castStrip = Regex("""(?is)<ul[^>]+class="[^"]*cast-strip[^"]*"[^>]*>(.*?)</ul>""").find(html)
        if (castStrip != null) {
            val strip = castStrip.groupValues[1]
            Regex("""(?is)<li[^>]*>(.*?)</li>""").findAll(strip).forEach { li ->
                val inner = li.groupValues[1]
                val img = Regex("""<img[^>]+src="([^"]+)"""", RegexOption.IGNORE_CASE).find(inner)?.groupValues?.get(1)
                val href = Regex("""<a[^>]+href="([^"]+)"""", RegexOption.IGNORE_CASE).find(inner)?.groupValues?.get(1)
                val name = Regex("""(?is)<h3[^>]*>\s*<a[^>]*>(.*?)</a>""").find(inner)?.groupValues?.get(1)?.cleanText()
                    ?: Regex("""<a[^>]+href="[^"]+"[^>]*>(.*?)</a>""", RegexOption.IGNORE_CASE)
                        .find(inner)?.groupValues?.get(1)?.cleanText().orEmpty()
                if (name.isNotBlank()) {
                    out += PornhwaDbCharacter(name = name, imageUrl = img?.cleanText(), url = href?.let { resolve(it, html) })
                }
            }
            if (out.isNotEmpty()) return out
        }
        // Fallback: character links anywhere (PornhwaDB SSR cards).
        val block = Regex("""(?is)<a[^>]+href="([^"]*character[^"]*)"[^>]*>(.*?)</a>""")
        for (m in block.findAll(html)) {
            val href = m.groupValues[1]
            val inner = m.groupValues[2]
            val img = Regex("""<img[^>]+src="([^"]+)"""", RegexOption.IGNORE_CASE).find(inner)?.groupValues?.get(1)
                ?: Regex("""<img[^>]+data-src="([^"]+)"""", RegexOption.IGNORE_CASE).find(inner)?.groupValues?.get(1)
            val name = Regex("""alt="([^"]+)"""", RegexOption.IGNORE_CASE).find(inner)?.groupValues?.get(1)?.cleanText()
                ?: inner.cleanText()
            if (name.isNotBlank() && name.length < 80) {
                out += PornhwaDbCharacter(name = name, imageUrl = img, url = href)
            }
        }
        return out
    }

    private fun parseChapters(html: String, pageUrl: String): List<PornhwaDbChapterScene> {
        val byNumber = LinkedHashMap<Float, PornhwaDbChapterScene>()
        val unnamed = ArrayList<PornhwaDbChapterScene>()

        fun put(scene: PornhwaDbChapterScene) {
            val num = scene.chapterNumber
            if (num == null) {
                unnamed += scene
                return
            }
            val existing = byNumber[num]
            byNumber[num] = when {
                existing == null -> scene
                existing.tags.isEmpty() && scene.tags.isNotEmpty() -> scene.copy(
                    url = existing.url ?: scene.url,
                    characters = existing.characters.ifEmpty { scene.characters },
                    type = existing.type ?: scene.type,
                )
                scene.tags.isEmpty() && existing.tags.isNotEmpty() -> existing.copy(
                    url = existing.url ?: scene.url,
                    type = scene.type ?: existing.type,
                )
                else -> existing
            }
        }

        // Embedded JSON scenes (PornhwaDB SSR includes the full payload):
        // {"chapterStart":3,"chapterEnd":null,"description":"...","tags":[...],"characters":[{name,image}]}
        val jsonish = html.replace("\\\"", "\"").replace("\\/", "/")
        val sceneRe = Regex(
            """"chapterStart":(\d+(?:\.\d+)?)(?:,"chapterEnd":(\d+(?:\.\d+)?|null))?,"description":"((?:[^"\\]|\\.)*)","pageStart":[^,]*,"pageEnd":[^,]*,"tags":\[([^\]]*)\],"characters":\[([^\]]*)\]""",
        )
        for (m in sceneRe.findAll(jsonish)) {
            val start = m.groupValues[1].toFloatOrNull() ?: continue
            val end = m.groupValues[2].toFloatOrNull()
            val tags = Regex(""""([^"]+)"""").findAll(m.groupValues[4]).map { it.groupValues[1].cleanText() }
                .filter { it.isNotBlank() }.toList()
            val charsInner = m.groupValues[5]
            val chars = Regex(
                """"name":"([^"]+)"(?:(?!\"name\").)*?"image":"([^"]*)"""",
                RegexOption.DOT_MATCHES_ALL,
            )
                .findAll(charsInner)
                .map { mm ->
                    PornhwaDbCharacter(
                        name = mm.groupValues[1].cleanText(),
                        imageUrl = mm.groupValues[2].takeIf { it.isNotBlank() },
                    )
                }
                .filter { !it.name.isBogusCharacterName() }
                .toList()
            put(
                PornhwaDbChapterScene(
                    name = m.groupValues[3].cleanText().ifBlank { "Chapter $start" },
                    url = null,
                    chapterNumber = start,
                    type = null,
                    chapterEnd = end,
                    tags = tags,
                    characters = chars,
                ),
            )
        }

        // Scene timeline: title="Ch. 3: Blowjob, Cumshot, Facial, Handjob"
        val timelineRe = Regex(
            """(?i)<a[^>]+href="([^"]+)\"[^>]*\btitle="Ch\.?\s*(\d+(?:\.\d+)?)\s*:\s*([^"]*)\"[^>]*>""",
        )
        for (m in timelineRe.findAll(html)) {
            val href = m.groupValues[1]
            val num = m.groupValues[2].toFloatOrNull() ?: continue
            val tags = m.groupValues[3].split(',').map { it.cleanText() }.filter { it.isNotBlank() }
            put(
                PornhwaDbChapterScene(
                    name = "Chapter ${formatChapterNumber(num)}",
                    url = resolve(href, pageUrl),
                    chapterNumber = num,
                    type = null,
                    tags = tags,
                ),
            )
        }

        // Reader chapter links (absolute PornhwaReader URLs on PornhwaDB SSR).
        val linkRe = Regex("""(?is)<a[^>]+href="([^"]*pornhwareader\.com/series/[^"]+)"[^>]*>(.*?)</a>""")
        for (m in linkRe.findAll(html)) {
            val href = m.groupValues[1]
            val inner = m.groupValues[2]
            val text = inner.cleanText().ifBlank { href.substringAfterLast('/').replace('-', ' ') }
            val chapterNum = Regex("""chapter[- ](\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
                .find(href)?.groupValues?.get(1)?.toFloatOrNull()
                ?: Regex("""(\d+(?:\.\d+)?)""").find(text)?.groupValues?.get(1)?.toFloatOrNull()
            val type = when {
                text.contains("uncensored", true) || href.contains("uncensored", true) -> "Uncensored"
                text.contains("standard", true) || href.contains("standard", true) -> "Standard"
                else -> null
            }
            if (chapterNum != null || text.contains("chapter", true)) {
                put(
                    PornhwaDbChapterScene(
                        name = text.ifBlank { "Chapter ${chapterNum ?: "?"}" },
                        url = href,
                        chapterNumber = chapterNum,
                        type = type,
                    ),
                )
            }
        }

        val merged = (byNumber.values + unnamed).distinctBy { it.url ?: it.name.lowercase() }
        return merged
    }

    private fun formatChapterNumber(num: Float): String =
        if (num % 1f == 0f) num.toInt().toString() else num.toString()

    private fun resolve(href: String, base: String): String = runCatching {
        URI(base).resolve(href).toString()
    }.getOrDefault(href)

    private fun String.cleanText(): String =
        replace(Regex("""<[^>]+>"""), " ")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&nbsp;", " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
}
