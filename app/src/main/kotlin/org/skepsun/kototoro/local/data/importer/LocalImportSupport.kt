package org.skepsun.kototoro.local.data.importer

import org.skepsun.kototoro.local.data.hasZipExtension
import java.util.Locale

enum class LocalImportKind {
    MANGA,
    NOVEL,
    VIDEO,
}

internal object LocalImportSupport {
    const val IMPORT_STAGING_PREFIX = ".kototoro_import_"

    private val videoExtensions = setOf("mp4", "mkv", "ts", "webm", "avi", "m3u8")
    private val novelExtensions = setOf("epub", "txt")
    private val imageExtensions = setOf(
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "avif", "svg", "html", "xhtml",
    )

    fun supportsFileName(fileName: String): Boolean {
        return hasZipExtension(fileName) || classifyFileName(fileName) != LocalImportKind.MANGA
    }

    fun classifyFileName(fileName: String): LocalImportKind {
        val extension = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when {
            extension in videoExtensions -> LocalImportKind.VIDEO
            extension in novelExtensions -> LocalImportKind.NOVEL
            else -> LocalImportKind.MANGA
        }
    }

    /**
     * A file that can be a chapter payload on its own: an archive (CBZ/ZIP/EPUB), a media file
     * or a novel text. Loose images alone do not make their parent folder a work containing
     * chapters — they are usually covers sitting next to chapter folders.
     */
    fun isWorkFileName(fileName: String): Boolean {
        return hasZipExtension(fileName) || classifyFileName(fileName) != LocalImportKind.MANGA
    }

    /** Any file the local parser can turn into content, images included. */
    fun isSupportedFileName(fileName: String): Boolean {
        return isWorkFileName(fileName) || isImageFileName(fileName)
    }

    fun isImageFileName(fileName: String): Boolean {
        val extension = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return extension in imageExtensions
    }

    /** True when [fileName] is importable while a specific content kind is forced. */
    fun isWorkFileForKind(fileName: String, overrideKind: LocalImportKind?): Boolean {
        return overrideKind == null || hasZipExtension(fileName) || classifyFileName(fileName) == overrideKind
    }

    /** Kind of a whole folder from all its file names, with the importer's video > novel > manga precedence. */
    fun classifyFileNames(fileNames: Collection<String>): LocalImportKind {
        if (fileNames.any { classifyFileName(it) == LocalImportKind.VIDEO }) {
            return LocalImportKind.VIDEO
        }
        if (fileNames.any { classifyFileName(it) == LocalImportKind.NOVEL }) {
            return LocalImportKind.NOVEL
        }
        return LocalImportKind.MANGA
    }

    fun contentFolderName(fileName: String): String {
        return fileName.substringBeforeLast('.').ifBlank { fileName }
    }
}
