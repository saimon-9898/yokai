package org.skepsun.kototoro.local.data.output

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DownloadIntegrityTest {

	@TempDir
	lateinit var root: File

	private fun jpeg(truncated: Boolean): ByteArray {
		val head = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
		val tail = if (truncated) byteArrayOf(0x01, 0x02) else byteArrayOf(0xFF.toByte(), 0xD9.toByte())
		return head + ByteArray(64) { (it * 7).toByte() } + tail
	}

	@Test
	fun `valid jpeg passes verification`() {
		val file = File(root, "good.jpg").apply { writeBytes(jpeg(truncated = false)) }
		DownloadIntegrity.verifyImageFile(file, file.length())
	}

	@Test
	fun `truncated jpeg is rejected`() {
		val file = File(root, "bad.jpg").apply { writeBytes(jpeg(truncated = true)) }
		assertThrows(IOException::class.java) { DownloadIntegrity.verifyImageFile(file) }
	}

	@Test
	fun `html error page served as image is rejected`() {
		val file = File(root, "page.jpg").apply { writeText("<html><body>403 Forbidden</body></html>") }
		assertThrows(IOException::class.java) { DownloadIntegrity.verifyImageFile(file) }
	}

	@Test
	fun `content-length mismatch is rejected`() {
		val file = File(root, "good.jpg").apply { writeBytes(jpeg(truncated = false)) }
		assertThrows(IOException::class.java) {
			DownloadIntegrity.verifyImageFile(file, file.length() + 10)
		}
	}

	@Test
	fun `zip archive requires index entry and minimum entries`() {
		val withIndex = File(root, "a.cbz")
		ZipOutputStream(withIndex.outputStream()).use { out ->
			out.putNextEntry(ZipEntry("index.json"))
			out.write("{}".toByteArray())
			out.closeEntry()
			out.putNextEntry(ZipEntry("00000000_00010001.jpg"))
			out.write(jpeg(truncated = false))
			out.closeEntry()
		}
		DownloadIntegrity.verifyZipArchive(withIndex, minEntries = 2, requireEntry = "index.json")

		assertThrows(IOException::class.java) {
			DownloadIntegrity.verifyZipArchive(withIndex, minEntries = 5)
		}
		assertThrows(IOException::class.java) {
			DownloadIntegrity.verifyZipArchive(withIndex, requireEntry = "missing.json")
		}
	}

	@Test
	fun `atomic replace swaps content and leaves no backup behind`() {
		val target = File(root, "index.json").apply { writeText("old") }
		val source = File(root, "index.json.tmp").apply { writeText("new-content") }
		DownloadIntegrity.replaceFileAtomically(source, target)
		assertEquals("new-content", target.readText())
		assertFalse(source.exists())
		assertFalse(File(root, "index.json.bak").exists())
	}

	@Test
	fun `writeTextAtomically replaces whole file`() {
		val target = File(root, "index.json").apply { writeText("old") }
		DownloadIntegrity.writeTextAtomically(target, "atomically-written")
		assertEquals("atomically-written", target.readText())
		assertTrue(root.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
	}
}
