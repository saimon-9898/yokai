package org.skepsun.kototoro.local.data.importer

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LocalImportSupportTest {

	@Test
	fun `supports media and novel files in addition to archives`() {
		assertTrue(LocalImportSupport.supportsFileName("episode-01.mp4"))
		assertTrue(LocalImportSupport.supportsFileName("volume-01.epub"))
		assertTrue(LocalImportSupport.supportsFileName("chapter-01.txt"))
		assertTrue(LocalImportSupport.supportsFileName("series.cbz"))
		assertFalse(LocalImportSupport.supportsFileName("cover.jpg"))
	}

	@Test
	fun `classifies file names by media kind`() {
		assertEquals(LocalImportKind.VIDEO, LocalImportSupport.classifyFileName("episode.mkv"))
		assertEquals(LocalImportKind.NOVEL, LocalImportSupport.classifyFileName("chapter.txt"))
		assertEquals(LocalImportKind.MANGA, LocalImportSupport.classifyFileName("archive.cbz"))
	}

	@Test
	fun `images are supported content but not standalone work files`() {
		assertTrue(LocalImportSupport.isSupportedFileName("page-01.JPG"))
		assertTrue(LocalImportSupport.isSupportedFileName("cover.webp"))
		assertFalse(LocalImportSupport.isWorkFileName("cover.jpg"))
		assertTrue(LocalImportSupport.isWorkFileName("chapter.cbz"))
		assertTrue(LocalImportSupport.isWorkFileName("episode.mkv"))
		assertFalse(LocalImportSupport.isSupportedFileName("backup.tachibk"))
		assertFalse(LocalImportSupport.isSupportedFileName("index.json"))
		assertFalse(LocalImportSupport.isSupportedFileName(".nomedia"))
	}

	@Test
	fun `forced kind accepts matching files and archives only`() {
		assertTrue(LocalImportSupport.isWorkFileForKind("episode.mp4", LocalImportKind.VIDEO))
		assertTrue(LocalImportSupport.isWorkFileForKind("chapter.cbz", LocalImportKind.VIDEO))
		assertFalse(LocalImportSupport.isWorkFileForKind("episode.mp4", LocalImportKind.MANGA))
		assertTrue(LocalImportSupport.isWorkFileForKind("anything.bin", null))
	}

	@Test
	fun `classifies a folder from all descendant file names`() {
		assertEquals(
			LocalImportKind.VIDEO,
			LocalImportSupport.classifyFileNames(listOf("cover.jpg", "01.mp4", "02.mp4")),
		)
		assertEquals(
			LocalImportKind.NOVEL,
			LocalImportSupport.classifyFileNames(listOf("cover.jpg", "book.epub")),
		)
		assertEquals(
			LocalImportKind.MANGA,
			LocalImportSupport.classifyFileNames(listOf("001.jpg", "002.jpg")),
		)
	}

	@Test
	fun `derives stable folder name from imported file name`() {
		assertEquals("episode-01", LocalImportSupport.contentFolderName("episode-01.mp4"))
		assertEquals("volume-01", LocalImportSupport.contentFolderName("volume-01.epub"))
		assertEquals("README", LocalImportSupport.contentFolderName("README"))
	}
}
