package org.skepsun.kototoro.core.image

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.core.net.toUri
import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import coil3.toAndroidUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import okio.Buffer
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import org.skepsun.kototoro.core.util.ext.MimeType
import org.skepsun.kototoro.core.util.ext.printStackTraceDebug
import org.skepsun.kototoro.local.data.LocalStorageCache
import org.skepsun.kototoro.parsers.util.runCatchingCancellable
import java.io.File
import coil3.Uri as CoilUri

/**
 * Renders a representative frame of a local video as an image. A video URI opts in by carrying the
 * [FRAGMENT] marker (see [toVideoFrameUri]), so ordinary file/content URIs are never intercepted.
 *
 * The very first frame is usually black or a logo, so a few candidate positions are sampled and the
 * first one that is not nearly uniform wins.
 */
class VideoFrameFetcher(
    private val uri: Uri,
    private val context: Context,
    private val cache: LocalStorageCache,
) : Fetcher {

    override suspend fun fetch(): SourceFetchResult {
        val file = cachedFrame(context, cache, uri.buildUpon().fragment(null).build(), preferEmbeddedCover = true)
            ?: throw java.io.IOException("Cannot extract a video frame from $uri")
        return SourceFetchResult(
            source = ImageSource(file.toOkioPath(), FileSystem.SYSTEM),
            mimeType = "image/jpeg",
            dataSource = DataSource.DISK,
        )
    }

    class Factory(private val cache: LocalStorageCache) : Fetcher.Factory<CoilUri> {

        override fun create(data: CoilUri, options: Options, imageLoader: ImageLoader): Fetcher? {
            val androidUri = data.toAndroidUri()
            return if (androidUri.isVideoFrameUri() || androidUri.isLikelyVideoFile()) {
                VideoFrameFetcher(androidUri, options.context, cache)
            } else {
                null
            }
        }
    }

    companion object {

        const val FRAGMENT = "kototoro-video-frame"
        private const val MAX_DIMENSION = 640
        private const val STORED_JPEG_QUALITY = 85
        private const val MAX_COVER_DIMENSION = 1080
        private const val DARK_LUMA = 24
        private const val FLAT_STDDEV = 8.0

        fun Uri.isVideoFrameUri() = fragment == FRAGMENT

        fun Uri.isLikelyVideoFile(): Boolean {
            val name = (lastPathSegment ?: path ?: toString()).substringBefore('?').substringBefore('#')
            val ext = name.substringAfterLast('.', "").lowercase()
            return ext in VIDEO_EXTENSIONS
        }

        fun Uri.toVideoFrameUri(): Uri = buildUpon().fragment(FRAGMENT).build()

        fun String.toVideoFrameUrl(): String = toUri().toVideoFrameUri().toString()

        /**
         * The stored JPEG of [uri]'s representative frame, extracting and storing it on first use. The key carries the
         * file's size and modification time, so a replaced video is extracted again instead of showing the old frame.
         */
        suspend fun cachedFrame(
            context: Context,
            cache: LocalStorageCache,
            uri: Uri,
            preferEmbeddedCover: Boolean = false,
        ): File? {
            val kind = if (preferEmbeddedCover) "video-cover" else "video-frame"
            val key = "$kind:$uri:${fileSignature(context, uri)}"
            runCatchingCancellable { cache[key] }.getOrNull()?.let { return it }
            // A video the platform cannot open (missing, unreadable, unsupported codec) is "no frame", never a crash.
            val bitmap = runCatchingCancellable {
                runInterruptible(Dispatchers.IO) {
                    // An embedded cover (MP4 covr, Matroska cover attachment) beats any frame of the video.
                    (if (preferEmbeddedCover) embeddedCover(context, uri) else null)
                        ?: extractFrame(context, uri)
                        ?: extractFrameFromDirectory(context, uri)
                }
            }.onFailure { it.printStackTraceDebug() }.getOrNull() ?: return null
            return runCatchingCancellable {
                val buffer = Buffer()
                withContext(Dispatchers.Default) {
                    bitmap.compress(Bitmap.CompressFormat.JPEG, STORED_JPEG_QUALITY, buffer.outputStream())
                }
                cache.set(key, buffer, MimeType("image/jpeg"))
            }.onFailure { it.printStackTraceDebug() }.getOrNull()
        }

        private fun embeddedCover(context: Context, uri: Uri): Bitmap? {
            val bytes = EmbeddedVideoCover.read(context, uri) ?: return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_COVER_DIMENSION) sample *= 2
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        }

        private fun fileSignature(context: Context, uri: Uri): String = runCatching {
            if (uri.scheme == "file") {
                val file = File(requireNotNull(uri.path))
                "${file.length()}:${file.lastModified()}"
            } else {
                context.contentResolver.query(
                    uri,
                    arrayOf(OpenableColumns.SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val size = cursor.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 }
                            ?.let(cursor::getLong) ?: 0L
                        val modified = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                            .takeIf { it >= 0 }?.let(cursor::getLong) ?: 0L
                        "$size:$modified"
                    } else {
                        null
                    }
                } ?: "0:0"
            }
        }.getOrDefault("0:0")

        private fun extractFrameFromDirectory(context: Context, uri: Uri): Bitmap? {
            val child = firstVideoChild(context, uri) ?: return null
            return embeddedCover(context, child) ?: extractFrame(context, child)
        }

        private fun firstVideoChild(context: Context, uri: Uri): Uri? {
            if (uri.scheme == "file" || uri.scheme == null) {
                val dir = File(requireNotNull(uri.path ?: uri.toString()))
                if (!dir.isDirectory) return null
                val first = dir.listFiles()?.sortedBy { it.name.lowercase() }?.firstOrNull { it.isFile && isVideoName(it.name) }
                return first?.let(Uri::fromFile)
            }
            // File-system fallback (works when MANAGE_EXTERNAL_STORAGE / direct file access is available)
            resolveLocalDir(context, uri)?.let { dir ->
                val first = dir.listFiles()?.sortedBy { it.name.lowercase() }?.firstOrNull { it.isFile && isVideoName(it.name) }
                if (first != null) return Uri.fromFile(first)
            }
            return runCatching {
                val treeId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
                val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: treeId ?: return null
                val treeUri = if (treeId != null) DocumentsContract.buildTreeDocumentUri(uri.authority, treeId) else uri
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
                val projection = arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                )
                context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                    val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    while (cursor.moveToNext()) {
                        val name = if (nameCol >= 0) cursor.getString(nameCol).orEmpty() else ""
                        val mime = if (mimeCol >= 0) cursor.getString(mimeCol).orEmpty() else ""
                        val isVideo = mime.startsWith("video/") || isVideoName(name)
                        if (!isVideo) continue
                        val childId = if (idCol >= 0) cursor.getString(idCol) ?: continue else continue
                        return DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                    }
                }
                null
            }.getOrNull()
        }

        private fun childIdOrNull(cursor: android.database.Cursor, idCol: Int): String? = cursor.getString(idCol)

        private fun resolveLocalDir(context: Context, uri: Uri): java.io.File? {
            val docId = runCatching {
                when {
                    android.provider.DocumentsContract.isDocumentUri(context, uri) -> android.provider.DocumentsContract.getDocumentId(uri)
                    uri.authority == "com.android.externalstorage.documents" -> uri.lastPathSegment
                    else -> null
                }
            }.getOrNull() ?: return null
            val parts = docId.split(":", limit = 2)
            if (parts.size != 2) return null
            val base = if (parts[0].equals("primary", true)) "/storage/emulated/0" else "/storage/${parts[0]}"
            val f = java.io.File(base, parts[1])
            return f.takeIf { it.isDirectory }
        }

        private fun isVideoName(name: String): Boolean {
            val ext = name.substringAfterLast('.', "").lowercase()
            return ext in VIDEO_EXTENSIONS
        }

        private val VIDEO_EXTENSIONS = setOf(
            "mp4", "mkv", "webm", "avi", "mov", "m4v", "3gp", "ts", "m2ts", "flv", "wmv"
        )

        internal fun extractFrame(context: Context, uri: Uri): Bitmap? {
            val retriever = MediaMetadataRetriever()
            try {
                setDataSourceCompat(context, retriever, uri)
                val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()?.takeIf { it > 0 }
                val positionsMs = if (durationMs == null) {
                    listOf(0L)
                } else if (durationMs < 4_000L) {
                    listOf(durationMs / 2)
                } else {
                    listOf(1_000L, durationMs / 10, durationMs / 4, durationMs / 2)
                }
                var fallback: Bitmap? = null
                for (position in positionsMs) {
                    val frame = retriever.getFrameAtTime(
                        position * 1_000L,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    )?.let(::downscale) ?: continue
                    if (!frame.isBlandFrame()) {
                        return frame
                    }
                    if (fallback == null) fallback = frame
                }
                return fallback ?: retriever.getFrameAtTime(-1L)?.let(::downscale)
            } finally {
                runCatching { retriever.release() }
            }
        }

        private fun setDataSourceCompat(context: Context, retriever: MediaMetadataRetriever, uri: Uri) {
            val scheme = uri.scheme
            if (scheme == "file" || scheme.isNullOrBlank()) {
                retriever.setDataSource(uri.path ?: uri.toString())
                return
            }
            try {
                retriever.setDataSource(context, uri)
            } catch (e: Exception) {
                val fd = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
                if (fd != null) {
                    fd.use { retriever.setDataSource(it.fileDescriptor) }
                    return
                }
                val file = resolveLocalFile(context, uri)
                if (file != null) {
                    retriever.setDataSource(file.absolutePath)
                    return
                }
                throw e
            }
        }

        private fun resolveLocalFile(context: Context, uri: Uri): java.io.File? {
            if (uri.scheme == "file") return uri.path?.let { java.io.File(it) }?.takeIf { it.isFile }
            runCatching {
                context.contentResolver.query(uri, arrayOf(android.provider.MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val path = c.getString(0)
                        if (!path.isNullOrBlank()) {
                            val f = java.io.File(path)
                            if (f.isFile) return f
                        }
                    }
                }
            }
            val docId = runCatching {
                when {
                    android.provider.DocumentsContract.isDocumentUri(context, uri) -> android.provider.DocumentsContract.getDocumentId(uri)
                    uri.authority == "com.android.externalstorage.documents" -> uri.lastPathSegment
                    else -> null
                }
            }.getOrNull()
            if (docId != null) {
                val parts = docId.split(":", limit = 2)
                if (parts.size == 2) {
                    val base = if (parts[0].equals("primary", true)) "/storage/emulated/0" else "/storage/${parts[0]}"
                    val f = java.io.File(base, parts[1])
                    if (f.isFile) return f
                }
            }
            val path = uri.path.orEmpty()
            val marker = "/document/primary:"
            val idx = path.indexOf(marker)
            if (idx >= 0) {
                val f = java.io.File("/storage/emulated/0", path.substring(idx + marker.length))
                if (f.isFile) return f
            }
            return null
        }

        private fun downscale(source: Bitmap): Bitmap {
            val longest = maxOf(source.width, source.height)
            if (longest <= MAX_DIMENSION) return source
            val scale = MAX_DIMENSION.toFloat() / longest
            val scaled = Bitmap.createScaledBitmap(
                source,
                (source.width * scale).toInt().coerceAtLeast(1),
                (source.height * scale).toInt().coerceAtLeast(1),
                true,
            )
            if (scaled !== source) source.recycle()
            return scaled
        }

        /** True for near-black or near-uniform frames (black intro, solid fade, plain logo card). */
        private fun Bitmap.isBlandFrame(): Boolean {
            val stepX = (width / 16).coerceAtLeast(1)
            val stepY = (height / 16).coerceAtLeast(1)
            var count = 0
            var sum = 0.0
            var sumSq = 0.0
            var y = 0
            while (y < height) {
                var x = 0
                while (x < width) {
                    val pixel = getPixel(x, y)
                    val luma = 0.299 * ((pixel shr 16) and 0xFF) +
                        0.587 * ((pixel shr 8) and 0xFF) +
                        0.114 * (pixel and 0xFF)
                    sum += luma
                    sumSq += luma * luma
                    count++
                    x += stepX
                }
                y += stepY
            }
            if (count == 0) return true
            val mean = sum / count
            val variance = (sumSq / count - mean * mean).coerceAtLeast(0.0)
            return mean < DARK_LUMA || Math.sqrt(variance) < FLAT_STDDEV
        }
    }
}
