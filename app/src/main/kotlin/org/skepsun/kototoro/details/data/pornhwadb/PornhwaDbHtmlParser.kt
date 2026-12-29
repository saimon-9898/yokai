package org.skepsun.kototoro.details.data.pornhwadb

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
        // fallback: meta keywords
        if (tags.isEmpty()) {
            Regex("""name="keywords"[^>]*content="([^"]+)"""", RegexOption.IGNORE_CASE).find(html)?.let { m ->
                m.groupValues[1].split(',').map { it.cleanText() }.filter { it.isNotBlank() }.forEach { tags += it }
            }
        }

        val characters = parseCharacters(html)
        val chapters = parseChapters(html)

        return PornhwaDbMetadata(
            title = title,
            url = pageUrl,
            rating = rating,
            tags = tags.toList(),
            characters = characters,
            chapters = chapters,
        )
    }

    private fun parseCharacters(html: String): List<PornhwaDbCharacter> {
        val out = linkedMapOf<String, PornhwaDbCharacter>()
        // Common SSR pattern: character card/link with image and name.
        val block = Regex("""(?is)<a[^>]+href="([^"]*character[^"]*)"[^>]*>(.*?)</a>""")
        for (m in block.findAll(html)) {
            val href = m.groupValues[1]
            val inner = m.groupValues[2]
            val img = Regex("""<img[^>]+src="([^"]+)"""", RegexOption.IGNORE_CASE).find(inner)?.groupValues?.get(1)
                ?: Regex("""<img[^>]+data-src="([^"]+)"""", RegexOption.IGNORE_CASE).find(inner)?.groupValues?.get(1)
            val name = Regex("""alt="([^"]+)"""", RegexOption.IGNORE_CASE).find(inner)?.groupValues?.get(1)?.cleanText()
                ?: inner.cleanText()
            if (name.isNotBlank() && name.length < 80) {
                out[name.lowercase()] = PornhwaDbCharacter(name = name, imageUrl = img, url = href)
            }
        }
        return out.values.toList()
    }

    private fun parseChapters(html: String): List<PornhwaDbChapterScene> {
        val out = ArrayList<PornhwaDbChapterScene>()
        // Look for pornhwareader chapter links with optional scene anchors.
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
            // tags/chars near link are hard to extract reliably from SSR; keep name/url/type.
            if (chapterNum != null || text.contains("chapter", true)) {
                out += PornhwaDbChapterScene(
                    name = text.ifBlank { "Chapter ${chapterNum ?: "?"}" },
                    url = href,
                    chapterNumber = chapterNum,
                    type = type,
                )
            }
        }
        // Deduplicate by url+name
        return out.distinctBy { it.url ?: it.name.lowercase() }
    }

    private fun String.cleanText(): String =
        replace(Regex("""<[^>]+>"""), " ")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&nbsp;", " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
}
