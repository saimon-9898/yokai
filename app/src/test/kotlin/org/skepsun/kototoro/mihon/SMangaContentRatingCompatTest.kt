package org.skepsun.kototoro.mihon

import eu.kanade.tachiyomi.source.model.SManga
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * Regression test for the keiyoushi extensions-lib 1.6 browse crash:
 * the lib conversion calls SManga.setContentRating(null) for sources that declare
 * no rating (e.g. HentaiRead), which must not throw in the host SMangaImpl.
 */
class SMangaContentRatingCompatTest {

	@Test
	fun `reflective setContentRating null does not throw`() {
		val manga = SManga.create()
		val setter = manga.javaClass.getMethod("setContentRating", SManga.ContentRating::class.java)
		// Simulates the lib jar bytecode: valueOf(...) catch -> aconst_null -> setContentRating.
		setter.invoke(manga, *arrayOf<Any?>(null))
		assertNull(manga.contentRating)
	}

	@Test
	fun `contentRating round-trips values and null`() {
		val manga = SManga.create()
		assertEquals(SManga.ContentRating.SAFE, manga.contentRating)
		manga.contentRating = SManga.ContentRating.ADULT
		assertEquals(SManga.ContentRating.ADULT, manga.contentRating)
		manga.contentRating = null
		assertNull(manga.contentRating)
	}

	@Test
	fun `copy tolerates null contentRating`() {
		val manga = SManga.create()
		manga.url = "/hentai/example/"
		manga.title = "Example"
		manga.contentRating = null
		val copy = manga.copy()
		assertNull(copy.contentRating)
		assertEquals("/hentai/example/", copy.url)
	}
}
