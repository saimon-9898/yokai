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

    @Test
    fun `cast strip characters parsed and bogus Characters link excluded`() {
        val html = """
            <html><head><meta property="og:title" content="Secret Class" /></head><body>
              <h1>Secret Class</h1>
              <a href="/characters">Characters</a>
              <ul class="cast-strip" id="cast-list">
                <li><article class="character-tile"><span class="portrait"><img src="https://img.pornhwadb.com/daeho.webp" /></span><h3><a href="/series/16/secret-class?character=Oh+Dae-Ho#chapters">Oh Dae-Ho</a></h3></article></li>
                <li><article class="character-tile"><span class="portrait"><img src="https://img.pornhwadb.com/eunae.webp" /></span><h3><a href="/series/16/secret-class?character=Jong+Eun-Ae#chapters">Jong Eun-Ae</a></h3></article></li>
              </ul>
              <figure class="scene-timeline"><ol>
                <li data-scenes="1"><a href="/series/16/secret-class?chapter=3#jumped" title="Ch. 3: Blowjob, Cumshot, Facial, Handjob"><span>Chapter 3</span></a></li>
              </ol></figure>
              <a href="https://pornhwareader.com/series/16/secret-class/chapter-3">Chapter 3</a>
            </body></html>
        """.trimIndent()

        val meta = PornhwaDbHtmlParser.parseMetadata(html, "https://pornhwadb.com/pornhwa/191/secret-class")

        requireNotNull(meta)
        assertEquals(listOf("Oh Dae-Ho", "Jong Eun-Ae"), meta.characters.map { it.name })
        assertEquals("https://img.pornhwadb.com/daeho.webp", meta.characters[0].imageUrl)
        val ch3 = meta.chapters.first { it.chapterNumber == 3f }
        assertEquals(listOf("Blowjob", "Cumshot", "Facial", "Handjob"), ch3.tags)

        val pornhwaMeta = meta.metaFor(3f)
        requireNotNull(pornhwaMeta)
        assertTrue(pornhwaMeta.matches(setOf("blowjob"), emptySet()))
        assertTrue(!pornhwaMeta.matches(setOf("Threesome"), emptySet()))
    }

    @Test
    fun `cache is keyed by normalized title`() {
        PornhwaDbCache.clear()
        val meta = PornhwaDbMetadata(
            title = "Secret Class",
            url = "https://pornhwadb.com/pornhwa/191/secret-class",
            chapters = listOf(
                PornhwaDbChapterScene(name = "Chapter 321", chapterNumber = 321f, tags = listOf("Creampie")),
            ),
        )
        PornhwaDbCache.put(meta)
        assertEquals(meta, PornhwaDbCache.get("secret class"))
        assertEquals(meta, PornhwaDbCache.get("  Secret-Class "))
        assertEquals(listOf("Creampie"), PornhwaDbCache.metaFor("Secret Class", 321f)?.tags)
        PornhwaDbCache.clear()
    }

    @Test
    fun `parses embedded JSON scenes with chapter ranges from SSR`() {
        val html = """
            <html><head><meta property="og:title" content="Secret Class" /></head><body>
              <h1>Secret Class</h1>
              <script>self.__next_f.push([1,"{\"chapters\":[{\"id\":49572,\"chapterStart\":4,\"chapterEnd\":6,\"description\":\"NP, Blowjob\",\"pageStart\":null,\"pageEnd\":null,\"tags\":[\"Blowjob\",\"Frottage\"],\"characters\":[{\"id\":6499,\"name\":\"Jong Eun-Ae\",\"image\":\"https://images.pornhwadb.com/characters/Secret_Class/Jong_Eun-Ae.jpg\"}]}]}"])</script>
            </body></html>
        """.trimIndent()

        val meta = PornhwaDbHtmlParser.parseMetadata(html, "https://pornhwadb.com/pornhwa/191/secret-class")
        requireNotNull(meta)
        val scene = meta.chapters.firstOrNull { it.chapterNumber == 4f }
        requireNotNull(scene)
        assertEquals(6f, scene.chapterEnd)
        assertEquals(listOf("Blowjob", "Frottage"), scene.tags)
        assertEquals(listOf("Jong Eun-Ae"), scene.characters.map { it.name })
        // Chapter 5 falls inside the grouped scene range 4..6.
        assertEquals(listOf("Blowjob", "Frottage"), meta.metaFor(5f)?.tags)
        assertEquals(null, meta.metaFor(9f))
    }

    @Test
    fun `cache alias title resolves canonical metadata by source title`() {
        PornhwaDbCache.clear()
        val meta = PornhwaDbMetadata(
            title = "Secret Class",
            url = "https://pornhwadb.com/pornhwa/191/secret-class",
            chapters = listOf(
                PornhwaDbChapterScene(name = "Chapter 3", chapterNumber = 3f, tags = listOf("Blowjob")),
            ),
        )
        PornhwaDbCache.put(meta, aliasTitle = "Secret Class [Ongoing]")

        assertEquals(meta, PornhwaDbCache.get("Secret Class"))
        assertEquals(meta, PornhwaDbCache.get("secret class ongoing"))
        assertEquals(listOf("Blowjob"), PornhwaDbCache.metaFor("Secret Class [Ongoing]", 3f)?.tags)
        PornhwaDbCache.clear()
    }
}
