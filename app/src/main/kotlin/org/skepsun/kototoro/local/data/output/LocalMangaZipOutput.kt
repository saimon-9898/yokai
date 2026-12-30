package org.skepsun.kototoro.local.data.output

import androidx.annotation.WorkerThread
import com.github.tvbox.osc.base.App
import com.hippo.unifile.UniFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.internal.closeQuietly
import org.skepsun.kototoro.core.model.isLocal
import org.skepsun.kototoro.core.util.MimeTypes
import org.skepsun.kototoro.core.util.ext.MimeType
import org.skepsun.kototoro.core.util.ext.deleteAwait
import org.skepsun.kototoro.core.util.ext.readText
import org.skepsun.kototoro.core.zip.ZipOutput
import org.skepsun.kototoro.local.data.ContentIndex
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipFile

class LocalContentZipOutput(
    rootFile: UniFile,
    manga: Content,
    cacheDir: File,
    /** Directory holding [rootFile], used to replace the archive atomically; null = stream copy. */
    private val parentFile: UniFile? = null,
) : LocalContentOutput(rootFile, cacheDir) {

    val output = ZipOutput(File.createTempFile("content_", SUFFIX_TMP, cacheDir))
    val index = ContentIndex(null)
    private val mutex = Mutex()
    @Volatile
    private var finished = false

    init {
        if (!manga.isLocal) {
            index.setContentInfo(manga)
        }
    }

    override suspend fun mergeWithExisting() = mutex.withLock {
        if (rootFile.exists() && rootFile.length() > 0L) {
            runInterruptible(Dispatchers.IO) {
                val existing = File.createTempFile("existing_", ".cbz", cacheDir)
                try {
                    rootFile.openInputStreamCompat().use { input -> existing.outputStream().use(input::copyTo) }
                    mergeWith(existing)
                } finally {
                    existing.delete()
                }
            }
        }
    }

    override suspend fun addCover(file: File, type: MimeType?) = mutex.withLock {
        val name = buildString {
            append(FILENAME_PATTERN.format(0, 0, 0))
            MimeTypes.getExtension(type)?.let { ext ->
                append('.')
                append(ext)
            }
        }
        runInterruptible(Dispatchers.IO) {
            output.put(name, file)
        }
        index.setCoverEntry(name)
    }

    override suspend fun addPage(chapter: IndexedValue<ContentChapter>, file: File, pageNumber: Int, type: MimeType?) =
        mutex.withLock {
            val name = buildString {
                append(FILENAME_PATTERN.format(chapter.value.branch.hashCode(), chapter.index + 1, pageNumber))
                MimeTypes.getExtension(type)?.let { ext ->
                    append('.')
                    append(ext)
                }
            }
            runInterruptible(Dispatchers.IO) {
                output.put(name, file)
            }
            index.addChapter(chapter, null, null)
        }

    override suspend fun putChapterImages(chapterId: Long, remoteImages: Map<String, String>) =
        mutex.withLock {
            index.putChapterImages(chapterId, remoteImages)
        }

    override suspend fun flushChapter(chapter: ContentChapter): Boolean = false

    override suspend fun finish() = mutex.withLock {
        runInterruptible(Dispatchers.IO) {
            output.use { output ->
                output.put(ENTRY_NAME_INDEX, index.toString())
                output.finish()
            }
            // Verify before touching the existing archive (Kotatsu parity): streaming the
            // new zip over the old one used to destroy a good download when the copy was
            // interrupted, leaving a corrupt .cbz behind.
            DownloadIntegrity.verifyZipArchive(
                file = output.file,
                minEntries = 1,
                requireEntry = ENTRY_NAME_INDEX,
            )
            val targetName = rootFile.name?.takeIf(String::isNotBlank)
            val parent = parentFile
            if (parent != null && targetName != null) {
                parent.replaceChildWithSourceFile(
                    output.file,
                    targetName,
                    App.getInstance().contentResolver,
                )
            } else {
                output.file.inputStream().use { input -> rootFile.openOutputStream().use(input::copyTo) }
            }
            output.file.delete()
        }
        finished = true
        Unit
    }

    override suspend fun cleanup() = mutex.withLock {
        output.file.deleteAwait()
        // The empty .cbz pre-created by getOrCreate must not survive a failed download:
        // an empty archive parses as a broken title in the library scan.
        if (!finished && runCatching { rootFile.length() }.getOrDefault(0L) <= 0L) {
            runCatching { rootFile.delete() }
        }
        Unit
    }

    override fun close() {
        output.close()
    }

    @WorkerThread
    private fun mergeWith(other: File) {
        var otherIndex: ContentIndex? = null
        ZipFile(other).use { zip ->
            for (entry in zip.entries()) {
                if (entry.name == ENTRY_NAME_INDEX) {
                    otherIndex = ContentIndex(
                        zip.getInputStream(entry).use {
                            it.reader().readText()
                        },
                    )
                } else {
                    output.copyEntryFrom(zip, entry)
                }
            }
        }
        otherIndex?.getContentInfo()?.chapters?.withIndex()?.let { chapters ->
            for (chapter in chapters) {
                index.addChapter(chapter, null)
            }
        }
    }

    companion object {

        private const val FILENAME_PATTERN = "%08d_%04d%04d"

        suspend fun filterChapters(
            file: UniFile,
            manga: Content,
            idsToRemove: Set<Long>,
            cacheDir: File,
        ) {
            val localFile = runInterruptible(Dispatchers.IO) {
                File.createTempFile("filter_", ".cbz", cacheDir).also { target ->
                    file.openInputStreamCompat().use { input -> target.outputStream().use(input::copyTo) }
                }
            }
            try {
                filterChapters(localFile, manga, idsToRemove)
                runInterruptible(Dispatchers.IO) {
                    // Replace only after the filtered archive is verified on disk; streaming
                    // it over the live archive truncates the good copy first.
                    val parent = file.filePath
                        ?.let { path -> File(path).parentFile }
                        ?.let { dir -> UniFile.fromFile(dir) }
                    val targetName = file.name?.takeIf(String::isNotBlank)
                    if (parent != null && targetName != null) {
                        parent.replaceChildWithSourceFile(
                            localFile,
                            targetName,
                            App.getInstance().contentResolver,
                        )
                    } else {
                        localFile.inputStream().use { input -> file.openOutputStream().use(input::copyTo) }
                    }
                }
            } finally {
                runInterruptible(Dispatchers.IO) { localFile.delete() }
            }
        }

        suspend fun filterChapters(file: File, manga: Content, idsToRemove: Set<Long>) =
            runInterruptible(Dispatchers.IO) {
                val subject = LocalContentZipOutput(
                    checkNotNull(UniFile.fromFile(file)) { "Cannot resolve UniFile for $file" },
                    manga,
                    file.parentFile ?: file,
                )
                try {
                    ZipFile(file).use { zip ->
                        val index = ContentIndex(zip.readText(zip.getEntry(ENTRY_NAME_INDEX)))
                        idsToRemove.forEach { id -> index.removeChapter(id) }
                        val remainingChapters = requireNotNull(index.getContentInfo()?.chapters) {
                            "Corrupted content index in $file: no chapters found"
                        }
                            .filter { it.id !in idsToRemove }
                        val chapterPaths = remainingChapters.mapNotNull {
                            index.getChapterFileName(it.id)?.takeIf(String::isNotEmpty)
                        }
                        val patterns = remainingChapters.map(index::getChapterNamesPattern)
                        val coverEntryName = index.getCoverEntry()
                        for (entry in zip.entries()) {
                            when {
                                entry.name == ENTRY_NAME_INDEX -> {
                                    subject.output.put(ENTRY_NAME_INDEX, index.toString())
                                }

                                entry.isDirectory -> {
                                    subject.output.addDirectory(entry.name)
                                }

                                entry.name == coverEntryName -> {
                                    subject.output.copyEntryFrom(zip, entry)
                                }

                                else -> {
                                    val name = entry.name.substringAfterLast('/').substringBeforeLast('.')
                                    if (chapterPaths.any { entry.name == it || entry.name.startsWith("$it/") } ||
                                        patterns.any { it.matches(name) }
                                    ) {
                                        subject.output.copyEntryFrom(zip, entry)
                                    }
                                }
                            }
                        }
                        subject.output.finish()
                        subject.output.close()
                    }
                    DownloadIntegrity.verifyZipArchive(
                        file = subject.output.file,
                        minEntries = 1,
                        requireEntry = ENTRY_NAME_INDEX,
                    )
                    Files.move(
                        subject.output.file.toPath(),
                        file.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                } catch (e: Throwable) {
                    subject.closeQuietly()
                    try {
                        subject.output.file.delete()
                    } catch (e2: Throwable) {
                        e.addSuppressed(e2)
                    }
                    throw e
                }
            }
    }
}
