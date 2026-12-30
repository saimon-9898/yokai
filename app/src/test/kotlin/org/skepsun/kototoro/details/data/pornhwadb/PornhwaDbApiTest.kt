package org.skepsun.kototoro.details.data.pornhwadb

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PornhwaDbApiTest {

    @Test
    fun `parse search hits skips blank slugs and falls back title to slug`() {
        val body = """
            {"data":[
              {"id":191,"title":"Secret Class","slug":"secret-class"},
              {"id":7,"slug":"no-title-row"},
              {"id":8,"title":"Blank Slug","slug":"  "}
            ]}
        """.trimIndent()

        val hits = parsePornhwaSearchHits(body)

        assertEquals(2, hits.size)
        assertEquals(PornhwaDbSearchHit(id = 191, slug = "secret-class", title = "Secret Class"), hits[0])
        assertEquals("no-title-row", hits[1].title)
    }

    @Test
    fun `pick prefers exact slug then normalized title then first hit`() {
        val candidates = listOf(
            PornhwaDbSearchHit(id = 1, slug = "secret-class-2", title = "Secret Class 2"),
            PornhwaDbSearchHit(id = 191, slug = "secret-class", title = "Secret Class"),
        )

        assertEquals(191, pickPornhwaSearchHit(candidates, "secret-class")?.id)
        assertEquals(191, pickPornhwaSearchHit(candidates, "Secret-Class")?.id)
        assertEquals(1, pickPornhwaSearchHit(candidates, "unrelated-title")?.id)
        assertNull(pickPornhwaSearchHit(emptyList(), "secret-class"))
    }

    @Test
    fun `pick matches normalized title when slugs differ`() {
        val candidates = listOf(
            PornhwaDbSearchHit(id = 5, slug = "some-other-slug", title = "My Title (Official)"),
            PornhwaDbSearchHit(id = 6, slug = "my-title", title = "My Title"),
        )

        val picked = pickPornhwaSearchHit(candidates, "my-title")

        assertTrue(picked?.id == 6)
    }
}
