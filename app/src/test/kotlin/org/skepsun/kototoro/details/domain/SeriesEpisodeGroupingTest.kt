package org.skepsun.kototoro.details.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SeriesEpisodeGroupingTest {

	private data class Fake(val title: String, val url: String, val id: Long)

	private fun fake(number: Int, base: String = BASE) = Fake(
		title = "$base $number",
		url = "/hentai/${base.lowercase().replace(Regex("[^a-z0-9]+"), "-")}-$number/",
		id = number.toLong(),
	)

	@Test
	fun `parses HentaiRead numbered episode titles`() {
		val parsed = SeriesEpisodeGrouping.parseEpisodeSuffix("boku no kaa-san, boku no suki na hito 1")
		assertEquals("boku no kaa-san, boku no suki na hito", parsed?.baseTitle)
		assertEquals(1f, parsed?.episodeNumber)
	}

	@Test
	fun `parses decimal and keyword episode forms`() {
		assertEquals(1.5f, SeriesEpisodeGrouping.parseEpisodeSuffix("Some Manga 1.5")?.episodeNumber)
		assertEquals("Some Manga", SeriesEpisodeGrouping.parseEpisodeSuffix("Some Manga Episode 12")?.baseTitle)
		assertEquals(12f, SeriesEpisodeGrouping.parseEpisodeSuffix("Some Manga Episode 12")?.episodeNumber)
		assertEquals(3f, SeriesEpisodeGrouping.parseEpisodeSuffix("Some Manga #3")?.episodeNumber)
		assertEquals(4f, SeriesEpisodeGrouping.parseEpisodeSuffix("Some Manga [4]")?.episodeNumber)
		assertEquals(5f, SeriesEpisodeGrouping.parseEpisodeSuffix("Some Manga - 05")?.episodeNumber)
		assertEquals(6f, SeriesEpisodeGrouping.parseEpisodeSuffix("Some Manga Part 6")?.episodeNumber)
	}

	@Test
	fun `rejects titles without a trailing episode number`() {
		assertNull(SeriesEpisodeGrouping.parseEpisodeSuffix("Some Manga"))
		assertNull(SeriesEpisodeGrouping.parseEpisodeSuffix("2024"))
		assertNull(SeriesEpisodeGrouping.parseEpisodeSuffix("Some Manga 2 Advanced"))
		assertNull(SeriesEpisodeGrouping.parseEpisodeSuffix(""))
	}

	@Test
	fun `groups all nine HentaiRead episodes in order`() {
		val current = fake(1)
		val candidates = (9 downTo 1).map { fake(it) } + Fake("Unrelated Work 1", "/hentai/unrelated-1/", 100L)
		val grouped = SeriesEpisodeGrouping.groupEpisodes(
			currentTitle = current.title,
			currentUrl = current.url,
			currentId = current.id,
			candidates = candidates,
			titleOf = Fake::title,
			urlOf = Fake::url,
			idOf = Fake::id,
		)
		assertEquals((1..9).map { it.toFloat() }, grouped?.map { it.episodeNumber })
		assertEquals(current.url, grouped?.first()?.candidate?.url)
	}

	@Test
	fun `grouping is punctuation and case insensitive`() {
		val current = fake(2)
		val candidates = listOf(
			current,
			Fake("BOKU NO KAA-SAN BOKU NO SUKI NA HITO 5", "/hentai/other-5/", 5L),
		)
		val grouped = SeriesEpisodeGrouping.groupEpisodes(
			currentTitle = current.title,
			currentUrl = current.url,
			currentId = current.id,
			candidates = candidates,
			titleOf = Fake::title,
			urlOf = Fake::url,
			idOf = Fake::id,
		)
		assertEquals(listOf(2f, 5f), grouped?.map { it.episodeNumber })
	}

	@Test
	fun `rejects grouping when current item is not among candidates`() {
		val current = fake(1)
		val grouped = SeriesEpisodeGrouping.groupEpisodes(
			currentTitle = current.title,
			currentUrl = current.url,
			currentId = current.id,
			candidates = listOf(fake(2), fake(3)),
			titleOf = Fake::title,
			urlOf = Fake::url,
			idOf = Fake::id,
		)
		assertNull(grouped)
	}

	@Test
	fun `rejects grouping with fewer than two distinct episodes and dedups urls`() {
		val current = fake(1)
		val duplicate = current.copy()
		val grouped = SeriesEpisodeGrouping.groupEpisodes(
			currentTitle = current.title,
			currentUrl = current.url,
			currentId = current.id,
			candidates = listOf(current, duplicate),
			titleOf = Fake::title,
			urlOf = Fake::url,
			idOf = Fake::id,
		)
		assertNull(grouped)
		assertTrue(SeriesEpisodeGrouping.normalizeSeriesTitle("A-B,  C") == "a b c")
	}

	@Test
	fun `detects language from brackets flags and urls`() {
		assertEquals("en", SeriesEpisodeGrouping.detectLanguage("Hametsu no Itte [English] 1")?.code)
		assertEquals("en", SeriesEpisodeGrouping.detectLanguage("Hametsu no Itte 1 [EN]")?.code)
		assertEquals("ja", SeriesEpisodeGrouping.detectLanguage("Hametsu no Itte (JP) 2")?.code)
		assertEquals("ko", SeriesEpisodeGrouping.detectLanguage("Hametsu no Itte 🇰🇷 3")?.code)
		assertEquals("en", SeriesEpisodeGrouping.detectLanguage("Hametsu no Itte 1", "/hentai/title-english-1/")?.code)
		assertEquals(null, SeriesEpisodeGrouping.detectLanguage("Hametsu no Itte 1"))
	}

	@Test
	fun `parses episode numbers around language markers`() {
		val before = SeriesEpisodeGrouping.parseEpisodeSuffix("Hametsu no Itte [English] 1")
		assertEquals("Hametsu no Itte", before?.baseTitle)
		assertEquals(1f, before?.episodeNumber)
		val after = SeriesEpisodeGrouping.parseEpisodeSuffix("Hametsu no Itte 2 [English]")
		assertEquals("Hametsu no Itte", after?.baseTitle)
		assertEquals(2f, after?.episodeNumber)
		// Non-language bracketed numbers stay episode markers, not language.
		assertEquals(4f, SeriesEpisodeGrouping.parseEpisodeSuffix("Some Manga [4]")?.episodeNumber)
	}

	@Test
	fun `unnumbered base entry groups as episode zero`() {
		val base = Fake("Hametsu no Itte", "/hentai/hametsu-base/", 0L)
		val one = Fake("Hametsu no Itte 1", "/hentai/hametsu-1/", 1L)
		val two = Fake("Hametsu no Itte 2", "/hentai/hametsu-2/", 2L)
		val grouped = SeriesEpisodeGrouping.groupEpisodes(
			currentTitle = one.title,
			currentUrl = one.url,
			currentId = one.id,
			candidates = listOf(two, base, one),
			titleOf = Fake::title,
			urlOf = Fake::url,
			idOf = Fake::id,
		)
		assertEquals(listOf(0f, 1f, 2f), grouped?.map { it.episodeNumber })
		assertEquals(base.url, grouped?.first()?.candidate?.url)
	}

	@Test
	fun `same language group preferred when current language is known`() {
		val en1 = Fake("Hametsu no Itte [English] 1", "/en/hametsu-1/", 1L)
		val en2 = Fake("Hametsu no Itte [English] 2", "/en/hametsu-2/", 2L)
		val jp1 = Fake("Hametsu no Itte [Japanese] 1", "/ja/hametsu-1/", 3L)
		val jp2 = Fake("Hametsu no Itte [Japanese] 2", "/ja/hametsu-2/", 4L)
		val grouped = SeriesEpisodeGrouping.groupEpisodes(
			currentTitle = en1.title,
			currentUrl = en1.url,
			currentId = en1.id,
			candidates = listOf(jp2, en2, jp1, en1),
			titleOf = Fake::title,
			urlOf = Fake::url,
			idOf = Fake::id,
		)
		assertEquals(listOf(1f, 2f), grouped?.map { it.episodeNumber })
		assertEquals(listOf("en", "en"), grouped?.map { it.language?.code })
	}

	@Test
	fun `mixed languages group together tagged when current language unknown`() {
		val en1 = Fake("Hametsu no Itte [English] 1", "/en/hametsu-1/", 1L)
		val jp1 = Fake("Hametsu no Itte [Japanese] 1", "/ja/hametsu-1/", 2L)
		val grouped = SeriesEpisodeGrouping.groupEpisodes(
			currentTitle = en1.title,
			currentUrl = en1.url,
			currentId = en1.id,
			candidates = listOf(jp1, en1),
			titleOf = Fake::title,
			urlOf = Fake::url,
			idOf = Fake::id,
		)
		// Current is English, but only one English episode exists, so both
		// language versions are kept (tagged) instead of dropping to one chapter.
		assertEquals(listOf("en", "ja"), grouped?.map { it.language?.code })
	}

	private companion object {
		const val BASE = "boku no kaa-san, boku no suki na hito"
	}
}
