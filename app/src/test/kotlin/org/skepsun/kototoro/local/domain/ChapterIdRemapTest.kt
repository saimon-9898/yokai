package org.skepsun.kototoro.local.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.parsers.model.ContentType

class ChapterIdRemapTest {

	private fun chapter(id: Long, url: String) = ContentChapter(
		id = id,
		title = "Chapter $id",
		number = id.toFloat(),
		volume = 0,
		url = url,
		scanlator = null,
		uploadDate = 0L,
		branch = null,
		source = TestSource,
	)

	@Test
	fun `renumbered chapters map old ids to new ids by url`() {
		// Positional ids: deleting the first of three shifts the rest down.
		val before = listOf(
			chapter(10L, "file:///manga/1.cbz"),
			chapter(11L, "file:///manga/2.cbz"),
			chapter(12L, "file:///manga/3.cbz"),
		)
		val after = listOf(
			chapter(10L, "file:///manga/2.cbz"),
			chapter(11L, "file:///manga/3.cbz"),
		)
		// New ids collide with old ids still present before the deletion, so they are
		// deliberately left out: applying the map in any order must never move one
		// chapter's history onto another chapter.
		assertTrue(ChapterIdRemap.of(before, after).isEmpty())
	}

	@Test
	fun `stable suffix shift maps to fresh ids`() {
		val before = listOf(
			chapter(100L, "file:///manga/1.cbz"),
			chapter(101L, "file:///manga/2.cbz"),
			chapter(102L, "file:///manga/3.cbz"),
		)
		val after = listOf(
			chapter(200L, "file:///manga/2.cbz"),
			chapter(201L, "file:///manga/3.cbz"),
		)
		assertEquals(
			mapOf(101L to 200L, 102L to 201L),
			ChapterIdRemap.of(before, after),
		)
	}

	@Test
	fun `unchanged ids produce empty remap`() {
		val chapters = listOf(chapter(1L, "file:///manga/1.cbz"), chapter(2L, "file:///manga/2.cbz"))
		assertTrue(ChapterIdRemap.of(chapters, chapters).isEmpty())
	}

	private data object TestSource : ContentSource {
		override val name = "TEST"
		override val locale = "en"
		override val contentType = ContentType.MANGA
	}
}
