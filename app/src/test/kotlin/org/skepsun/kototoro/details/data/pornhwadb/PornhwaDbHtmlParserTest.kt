package org.skepsun.kototoro.details.data.pornhwadb

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PornhwaDbHtmlParserTest {

    @Test
    fun `parses metadata characters and reader chapter links`() {
        val html = """
            <html><head>
              <meta property="og:title" content="Secret Class" />
              <meta name="keywords" content="Drama, Romance" />
            </head><body>
              <h1>Secret Class</h1>
              <div class="rating">4.44 / 5</div>
              <a href="/character/dohwa"><img src="https://img/dohwa.jpg" alt="Dohwa" />Dohwa</a>
              <a href="/character/chaeun"><img src="https://img/chaeun.jpg" alt="Chaeun" />Chaeun</a>
              <a href="https://pornhwareader.com/series/16/secret-class/chapter-321">Chapter 321 (Standard)</a>
              <a href="https://pornhwareader.com/series/16/secret-class/chapter-320">Chapter 320 (Uncensored)</a>
            </body></html>
        """.trimIndent()

        val meta = PornhwaDbHtmlParser.parseMetadata(html, "https://pornhwadb.com/pornhwa/191/secret-class")

        requireNotNull(meta)
        assertEquals("Secret Class", meta.title)
        assertEquals("4.44", meta.rating)
        assertTrue(meta.tags.contains("Drama"))
        assertEquals(listOf("Dohwa", "Chaeun"), meta.characters.map { it.name })
        assertEquals("https://img/dohwa.jpg", meta.characters.first().imageUrl)
        assertEquals(2, meta.chapters.size)
        assertEquals("Standard", meta.chapters[0].type)
        assertEquals("Uncensored", meta.chapters[1].type)
        assertEquals(321f, meta.chapters[0].chapterNumber)
    }

    @Test
    fun `builds PornhwaReader tag filter url`() {
        val url = PornhwaReaderUrl.chapterTagFilterUrl(
            "https://pornhwareader.com/series/16/secret-class/chapter-321",
            "Threesome",
        )
        assertEquals(
            "https://pornhwareader.com/series/16/secret-class?tag=Threesome#chapters",
            url,
        )
    }
}
