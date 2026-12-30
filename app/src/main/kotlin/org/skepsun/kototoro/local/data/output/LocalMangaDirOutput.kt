package org.skepsun.kototoro.local.data.output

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
import org.skepsun.kototoro.core.util.ext.isImage
import org.skepsun.kototoro.core.util.ext.toFileNameSafe
import org.skepsun.kototoro.core.zip.ZipOutput
import android.net.Uri
import org.skepsun.kototoro.local.data.ContentIndex
import org.skepsun.kototoro.local.data.LocalPdfPages
import org.skepsun.kototoro.local.data.input.LocalContentParser
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.util.nullIfEmpty
import java.io.File

class LocalContentDirOutput(
    rootFile: UniFile,
    manga: Content,
    cacheDir: File,
    updateContentInfo: Boolean = true,
) : LocalContentOutput(rootFile, cacheDir) {

    private data class ChapterOutput(val chapterId: Long, val zip: ZipOutput, val targetName: String)

    private val chaptersOutput = HashMap<ContentChapter, ChapterOutput>()
    // Chapters are only indexed once their archive is verified and in place (Kotatsu parity):
    // a chapter abandoned mid-download must never leave an index entry pointing at a missing
    // or half-written file.
    private val pendingChapters = HashMap<ContentChapter, Pair<IndexedValue<ContentChapter>, ChapterOutput>>()
    private val chapterPageCounts = HashMap<ContentChapter, Int>()
    val index = ContentIndex(rootFile.findFile(ENTRY_NAME_INDEX)?.openInputStreamCompatOrNull()?.bufferedReader()?.use { it.readText() })
    private val mutex = Mutex()

    init {
        if (updateContentInfo && !manga.isLocal) {
            index.setContentInfo(manga)
        }
    }

    override suspend fun mergeWithExisting() = Unit

    override suspend fun addCover(file: File, type: MimeType?) = mutex.withLock {
        val name = buildString {
            append("cover")
            MimeTypes.getExtension(type)?.let { ext ->
                append('.')
                append(ext)
            }
        }
        val actualName = runInterruptible(Dispatchers.IO) {
            val tmp = File.createTempFile("cover_", SUFFIX_TMP, cacheDir)
            try {
                file.inputStream().use { input -> tmp.outputStream().use(input::copyTo) }
                rootFile.replaceChildWithSourceFile(tmp, name, App.getInstance().contentResolver)
            } finally {
                tmp.delete()
            }
        }
        index.setCoverEntry(actualName)
        flushIndex()
    }

    override suspend fun addPage(chapter: IndexedValue<ContentChapter>, file: File, pageNumber: Int, type: MimeType?) =
        mutex.withLock {
            val output = chaptersOutput.getOrPut(chapter.value) {
                val targetName = chapterFileName(chapter)
                ChapterOutput(
                    chapterId = chapter.value.id,
                    zip = ZipOutput(File.createTempFile("chapter_", SUFFIX_TMP, cacheDir)),
                    targetName = targetName,
                )
            }
            val name = buildString {
                append(FILENAME_PATTERN.format(chapter.value.branch.hashCode(), chapter.index + 1, pageNumber))
                MimeTypes.getExtension(type)?.let { ext ->
                    append('.')
                    append(ext)
                }
            }
            runInterruptible(Dispatchers.IO) {
                output.zip.put(name, file)
            }
            pendingChapters[chapter.value] = chapter to output
            chapterPageCounts[chapter.value] = (chapterPageCounts[chapter.value] ?: 0) + 1
        }

    override suspend fun putChapterImages(chapterId: Long, remoteImages: Map<String, String>) =
        mutex.withLock {
            index.putChapterImages(chapterId, remoteImages)
            flushIndex()
        }

    override suspend fun flushChapter(chapter: ContentChapter): Boolean = mutex.withLock {
        val output = chaptersOutput.remove(chapter) ?: return@withLock false
        val pending = pendingChapters.remove(chapter)
        val pageCount = chapterPageCounts.remove(chapter) ?: 0
        val actualName = output.flushAndFinish(pageCount.coerceAtLeast(1))
        pending?.let { (indexed, _) -> index.addChapter(indexed, actualName, null) }
        index.setChapterFileName(output.chapterId, actualName)
        flushIndex()
        true
    }

    override suspend fun discardChapter(chapter: ContentChapter) = mutex.withLock {
        pendingChapters.remove(chapter)
        chapterPageCounts.remove(chapter)
        val output = chaptersOutput.remove(chapter) ?: return@withLock
        output.zip.closeQuietly()
        output.zip.file.deleteAwait()
    }

    override suspend fun finish() = mutex.withLock {
        for ((chapter, output) in chaptersOutput) {
            val pageCount = chapterPageCounts[chapter] ?: 0
            val actualName = output.flushAndFinish(pageCount.coerceAtLeast(1))
            pendingChapters[chapter]?.let { (indexed, _) ->
                index.addChapter(indexed, actualName, null)
            }
            index.setChapterFileName(output.chapterId, actualName)
        }
        chaptersOutput.clear()
        pendingChapters.clear()
        chapterPageCounts.clear()
        flushIndex()
    }

    override suspend fun cleanup() = mutex.withLock {
        for (output in chaptersOutput.values) {
            output.zip.closeQuietly()
            output.zip.file.deleteAwait()
        }
        chaptersOutput.clear()
        pendingChapters.clear()
        chapterPageCounts.clear()
    }

    override fun close() {
        for (output in chaptersOutput.values) {
            output.zip.closeQuietly()
        }
    }

    suspend fun deleteChapters(ids: Set<Long>) = mutex.withLock {
        val chapters = checkNotNull(
            (index.getContentInfo() ?: LocalContentParser(rootFile, cacheDir).getContent(withDetails = true).manga).chapters,
        ) {
            "No chapters found"
        }
        val knownIds = chapters.mapTo(HashSet(chapters.size), ContentChapter::id)
        // A stale chapter list (cached library entry, earlier partial removal) may name chapters the
        // index no longer has; skip those instead of refusing the whole batch.
        val targetIds = ids.filterTo(LinkedHashSet(ids.size)) { it in knownIds }
        // Ids the index no longer knows were already removed (or never downloaded): the
        // desired end state is reached, so a fully stale batch is a no-op, not an error.
        if (targetIds.isEmpty()) return@withLock

        var failure: Throwable? = null
        val selectedByFile = targetIds.groupBy { id -> index.getChapterFileName(id) }
        for ((fileName, selectedIds) in selectedByFile) {
            try {
                if (fileName != null) {
                    val hasRemainingReferences = chapters.any { chapter ->
                        chapter.id !in targetIds && index.getChapterFileName(chapter.id) == fileName
                    }
                    if (!hasRemainingReferences) {
                        deleteChapterFile(fileName)
                    }
                }
                selectedIds.forEach(index::removeChapter)
            } catch (e: Exception) {
                // Keep going: the caller flushes the index, so every chapter removed so far stays consistent.
                failure = failure?.apply { addSuppressed(e) } ?: e
            }
        }
        failure?.let { throw it }
    }

    private fun deleteChapterFile(fileName: String) {
        if (fileName.isEmpty()) {
            // Loose-image chapter at the title root. Never the cover: it is library
            // artwork shared by every remaining use of this folder, not a page.
            val coverName = index.getCoverEntry()
            rootFile.listFiles().orEmpty()
                .filter { child ->
                    child.isFile && child.name != coverName &&
                        MimeTypes.getMimeTypeFromExtension(child.name.orEmpty())?.isImage == true
                }
                .forEach { image -> check(image.delete()) { "Failed to delete chapter image: $image" } }
            return
        }
        // Already gone (removed by hand or by an interrupted earlier attempt): nothing left to delete.
        val chapterFile = rootFile.resolveRelative(fileName)?.takeIf { it.exists() } ?: return
        // Never the manga folder itself: a chapter address that resolved to the whole
        // folder would take every chapter with it (Kotatsu guard).
        check(runCatching { chapterFile.uri }.getOrNull() != runCatching { rootFile.uri }.getOrNull()) {
            "Chapter file resolves to the manga folder itself: $chapterFile"
        }
        val chapterUri = runCatching { chapterFile.uri }.getOrNull()
        val chapterPath = chapterFile.filePath
        check(chapterFile.delete()) { "Failed to delete chapter file: $chapterFile" }
        chapterUri?.let(LocalPdfPages::evictPdfRenderer)
        chapterPath?.let { path -> LocalPdfPages.evictPdfRenderer(File(path)) }
    }

    private fun UniFile.resolveRelative(relativePath: String): UniFile? {
        val segments = relativePath.split('/').filter(String::isNotEmpty)
        if (segments.any { it == "." || it == ".." }) return null
        return segments.fold(this as UniFile?) { parent, name ->
            parent?.findFile(name) ?: if (name.endsWith(".cbz", ignoreCase = true)) {
                parent?.findFile(name.substringBeforeLast('.'))
            } else {
                null
            }
        }
    }

    fun setIndex(newIndex: ContentIndex) {
        index.setFrom(newIndex)
    }

    private suspend fun ChapterOutput.flushAndFinish(minEntries: Int): String = runInterruptible(Dispatchers.IO) {
        val e: Throwable? = try {
            zip.finish()
            null
        } catch (e: Throwable) {
            e
        } finally {
            zip.close()
        }
        if (e == null) {
            try {
                // Never replace a good archive with an unverified one (Kotatsu parity).
                DownloadIntegrity.verifyZipArchive(zip.file, minEntries = minEntries)
                val actualName = rootFile.replaceChildWithSourceFile(
                    zip.file,
                    targetName,
                    App.getInstance().contentResolver,
                )
                zip.file.delete()
                actualName
            } catch (verifyError: Throwable) {
                zip.file.delete()
                throw verifyError
            }
        } else {
            zip.file.delete()
            throw e
        }
    }

    suspend fun addPageEbookChapter(
        chapter: IndexedValue<ContentChapter>,
        sourceFile: File,
        extension: String,
    ) = mutex.withLock {
        val safeExtension = extension.trimStart('.').lowercase().ifEmpty { "pdf" }
        val targetName = chapterFileNameWithExtension(chapter, safeExtension)
        var targetUri: Uri? = null
        var targetPath: String? = null
        val actualName = runInterruptible(Dispatchers.IO) {
            val storedName = rootFile.replaceChildWithSourceFile(
                sourceFile,
                targetName,
                App.getInstance().contentResolver,
            )
            rootFile.findFile(storedName)?.let { target ->
                targetUri = runCatching { target.uri }.getOrNull()
                targetPath = target.filePath
            }
            storedName
        }
        targetUri?.let(LocalPdfPages::evictPdfRenderer)
        targetPath?.let { path -> LocalPdfPages.evictPdfRenderer(File(path)) }
        index.addChapter(chapter, actualName, null)
        index.setChapterFileName(chapter.value.id, actualName)
        flushIndex()
    }

    private fun chapterFileName(chapter: IndexedValue<ContentChapter>): String {
        return chapterFileNameWithExtension(chapter, "cbz")
    }

    private fun chapterFileNameWithExtension(
        chapter: IndexedValue<ContentChapter>,
        extension: String,
    ): String {
        index.getChapterFileName(chapter.value.id)?.let {
            return it
        }
        val baseName = buildString {
            append(chapter.index)
            chapter.value.title?.nullIfEmpty()?.let {
                append('_')
                append(it.toFileNameSafe())
            }
            if (length > 32) {
                deleteRange(31, lastIndex)
            }
        }
        var i = 0
        while (true) {
            val name = (if (i == 0) baseName else baseName + "_$i") + ".$extension"
            if (rootFile.findFile(name) == null) {
                return name
            }
            i++
        }
    }

    private suspend fun flushIndex(): Unit = runInterruptible(Dispatchers.IO) {
        // Atomic replace (Kotatsu parity): an interrupted direct write used to truncate
        // index.json in place, making the whole title vanish from the library.
        val tmp = File.createTempFile("index_", SUFFIX_TMP, cacheDir)
        try {
            tmp.writeText(index.toString(), Charsets.UTF_8)
            rootFile.replaceChildWithSourceFile(tmp, ENTRY_NAME_INDEX, App.getInstance().contentResolver)
        } finally {
            tmp.delete()
        }
        Unit
    }

    /**
     * 添加完整的EPUB章节文件
     *
     * EPUB本身就是ZIP格式，保存为.epub文件以符合标准
     * 这个方法跳过ZipOutput，直接保存文件并更新index
     *
     * 同时解析EPUB内容，为每个EPUB内部章节创建ContentChapter
     *
     * 重要：删除原始章节，避免章节重复
     *
     * Requirements: 1.1, 1.2, 1.3, 2.1, 2.6, 5.1, 5.3
     * - 1.1: Preserve .epub extension
     * - 1.2: Do not convert EPUB to CBZ
     * - 1.3: Store in appropriate directory structure
     * - 2.1: Extract all spine references as individual chapters
     * - 2.6: Assign stable unique IDs to each internal chapter
     * - 5.1: Use formula for ID generation
     * - 5.3: Persist chapter mappings to database
     */
    suspend fun addEpubChapter(
        chapter: IndexedValue<ContentChapter>,
        epubFile: File,
        epubChapterMappingDao: org.skepsun.kototoro.core.db.dao.EpubChapterMappingDao? = null
    ) = mutex.withLock {
        android.util.Log.i("LocalContentDirOutput", "addEpubChapter: Starting, epubFile=${epubFile.absolutePath}, exists=${epubFile.exists()}, size=${epubFile.length()}")
        android.util.Log.i("LocalContentDirOutput", "addEpubChapter: Original chapter ID=${chapter.value.id}, title=${chapter.value.title}")
        android.util.Log.i("LocalContentDirOutput", "addEpubChapter: File extension=${epubFile.extension}")

        // Verify the file has .epub extension (Requirement 1.1)
        if (epubFile.extension != "epub") {
            android.util.Log.w("LocalContentDirOutput", "addEpubChapter: WARNING - File does not have .epub extension: ${epubFile.extension}")
        }

        // 第一步：记录需要隐藏的原始章节ID（用于过滤在线章节）
        try {
            android.util.Log.i("LocalContentDirOutput", "addEpubChapter: Step 1 - Hiding original chapter")

            // 删除本地章节文件（如果存在）
            val originalChapterFileName = index.getChapterFileName(chapter.value.id)
            android.util.Log.i("LocalContentDirOutput", "addEpubChapter: Original chapter file name: $originalChapterFileName")

            val originalChapterFile = originalChapterFileName?.let(rootFile::findFile)
            if (originalChapterFile != null && originalChapterFile.exists()) {
                android.util.Log.i("LocalContentDirOutput", "addEpubChapter: Deleting original chapter file: ${originalChapterFile.uri}")
                check(originalChapterFile.delete()) { "Failed to delete $originalChapterFile" }
                android.util.Log.i("LocalContentDirOutput", "addEpubChapter: Original chapter file deleted")
            } else {
                android.util.Log.i("LocalContentDirOutput", "addEpubChapter: No original chapter file to delete (file=$originalChapterFile, exists=${originalChapterFile?.exists()})")
            }

            // 从index中删除章节记录
            android.util.Log.i("LocalContentDirOutput", "addEpubChapter: Removing chapter from index")
            val removed = index.removeChapter(chapter.value.id)
            android.util.Log.i("LocalContentDirOutput", "addEpubChapter: Chapter removed from index: $removed")

            // 添加到隐藏列表（用于过滤在线章节）
            android.util.Log.i("LocalContentDirOutput", "addEpubChapter: Adding chapter to hidden list")
            index.addHiddenChapterId(chapter.value.id)
            android.util.Log.i("LocalContentDirOutput", "addEpubChapter: Chapter added to hidden list, hidden IDs: ${index.getHiddenChapterIds()}")

            android.util.Log.i("LocalContentDirOutput", "addEpubChapter: Step 1 completed - original chapter hidden")
        } catch (e: Exception) {
            android.util.Log.e("LocalContentDirOutput", "addEpubChapter: ERROR in step 1: ${e.message}", e)
            // 继续执行，不影响EPUB添加
        }

        // 第二步：保存EPUB文件（保持.epub扩展名，Requirement 1.1 & 1.2）
        // Generate filename that preserves .epub extension
        val requestedEpubName = generateEpubChapterFileName(chapter, epubFile)
        val chapterFileName = rootFile.replaceChildWithSourceFile(
            epubFile,
            requestedEpubName,
            App.getInstance().contentResolver,
        )
        val targetFile = rootFile.findFile(chapterFileName) ?: rootFile.createFileOrThrow(chapterFileName)

        android.util.Log.i("LocalContentDirOutput", "addEpubChapter: Target file=${targetFile.uri}")

        println("LocalContentDirOutput.addEpubChapter: File saved with .epub extension, size=${targetFile.length()}")

        // 第三步：解析EPUB并添加内部章节
        // Requirements 2.1, 2.6, 5.1, 5.3
        try {
            val epubParser = org.skepsun.kototoro.local.epub.LocalEpubParser(epubFile)
            val epubContent = epubParser.parseContent()
            val epubChapters = epubContent?.chapters

            if (epubChapters != null && epubChapters.isNotEmpty()) {
                println("LocalContentDirOutput.addEpubChapter: Found ${epubChapters.size} chapters in EPUB")

                // Initialize ChapterIdGenerator for stable ID generation (Requirement 5.1)
                val chapterIdGenerator = org.skepsun.kototoro.local.epub.ChapterIdGeneratorImpl()

                // Prepare list of chapter mappings for database storage (Requirement 5.3)
                val chapterMappings = mutableListOf<org.skepsun.kototoro.core.db.entity.EpubChapterMappingEntity>()

                // 为每个EPUB内部章节创建ContentChapter
                // 使用原始章节的index作为基础，确保章节顺序正确
                // Extract all spine references as individual chapters (Requirement 2.1)
                epubChapters.forEachIndexed { epubChapterIndex, epubChapter ->
                    // Generate stable unique ID for internal chapter (Requirement 2.6, 5.1)
                    val internalChapterId = chapterIdGenerator.generateEpubChapterId(
                        parentChapterId = chapter.value.id,
                        chapterIndex = epubChapterIndex
                    )

                    val subChapter = IndexedValue(
                        index = chapter.index, // 所有EPUB内部章节使用相同的index（原始卷章节的index）
                        value = epubChapter.copy(
                            id = internalChapterId, // Use generated stable ID
                            url = "${targetFile.uri}#chapter/$epubChapterIndex",
                            branch = chapter.value.branch,
                            source = org.skepsun.kototoro.core.model.LocalNovelSource,
                        )
                    )
                    index.addChapter(subChapter, chapterFileName)
                    println("LocalContentDirOutput.addEpubChapter: Added EPUB chapter ${epubChapterIndex}: ${epubChapter.title}, ID=${internalChapterId}")

                    // Create mapping entity for database storage (Requirement 5.3)
                    val mapping = org.skepsun.kototoro.core.db.entity.EpubChapterMappingEntity(
                        internalChapterId = internalChapterId,
                        parentChapterId = chapter.value.id,
                        epubFilePath = targetFile.uri.toString(),
                        epubFileName = targetFile.name ?: chapterFileName,
                        chapterIndex = epubChapterIndex,
                        chapterTitle = epubChapter.title ?: "Chapter ${epubChapterIndex + 1}",
                        createdAt = System.currentTimeMillis()
                    )
                    chapterMappings.add(mapping)
                }

                // Store chapter mappings in database (Requirement 5.3)
                if (epubChapterMappingDao != null && chapterMappings.isNotEmpty()) {
                    try {
                        epubChapterMappingDao.insertAll(chapterMappings)
                        println("LocalContentDirOutput.addEpubChapter: Stored ${chapterMappings.size} chapter mappings in database")
                    } catch (e: Exception) {
                        println("LocalContentDirOutput.addEpubChapter: Failed to store chapter mappings: ${e.message}")
                        e.printStackTrace()
                        // Continue even if database storage fails - the chapters are still in the index
                    }
                } else {
                    println("LocalContentDirOutput.addEpubChapter: No DAO provided or no mappings to store")
                }

                println("LocalContentDirOutput.addEpubChapter: Successfully added ${epubChapters.size} EPUB chapters")
            } else {
                println("LocalContentDirOutput.addEpubChapter: Failed to parse EPUB or no chapters found, adding as single chapter")
                // 如果解析失败，添加为单个章节
                index.addChapter(chapter, chapterFileName)
            }
        } catch (e: Exception) {
            println("LocalContentDirOutput.addEpubChapter: Error parsing EPUB: ${e.message}")
            e.printStackTrace()
            // 出错时添加为单个章节
            index.addChapter(chapter, chapterFileName)
        }

        flushIndex()

        println("LocalContentDirOutput.addEpubChapter: Index updated successfully")
    }

    /**
     * Generates a filename for EPUB chapter that preserves the .epub extension.
     *
     * Requirement 1.1: Preserve .epub extension
     * Requirement 1.2: Do not convert to .cbz
     */
    private fun generateEpubChapterFileName(chapter: IndexedValue<ContentChapter>, epubFile: File): String {
        // Check if the file already has .epub extension
        val baseFileName = if (epubFile.extension == "epub") {
            epubFile.name
        } else {
            "${epubFile.nameWithoutExtension}.epub"
        }

        // If file already exists, generate unique name
        var targetFileName = baseFileName
        var counter = 1
        while (rootFile.findFile(targetFileName) != null) {
            val nameWithoutExt = baseFileName.removeSuffix(".epub")
            targetFileName = "${nameWithoutExt}_${counter}.epub"
            counter++
        }

        return targetFileName
    }

    companion object {

        private const val FILENAME_PATTERN = "%08d_%04d%04d"
    }
}
