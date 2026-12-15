package org.skepsun.kototoro.video.ui

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.LruCache
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Extracts small preview frames at a playback position for scrub/seek UI.
 * Results are cached per 5-second bucket; extraction failures (unsupported
 * containers/streams such as HLS) simply yield null and callers fall back to
 * showing time info only.
 */
@Singleton
class VideoFramePreviews @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    private val cache = LruCache<String, Bitmap>(32)
    private val durationCache = HashMap<String, Long>()

    suspend fun durationMs(url: String, headers: Map<String, String>): Long? =
        withContext(Dispatchers.IO) {
            durationCache[url]?.let { return@withContext it }
            val retriever = MediaMetadataRetriever()
            try {
                configure(retriever, url, headers)
                val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()?.takeIf { it > 0L } ?: return@withContext null
                synchronized(durationCache) { durationCache[url] = duration }
                duration
            } catch (_: Exception) {
                null
            } finally {
                runCatching { retriever.release() }
            }
        }

    suspend fun frameAt(url: String, headers: Map<String, String>, positionMs: Long): Bitmap? =
        withContext(Dispatchers.IO) {
            val bucketMs = (positionMs.coerceAtLeast(0L) / BUCKET_MS) * BUCKET_MS
            val key = "$url#$bucketMs"
            cache.get(key)?.let { return@withContext it }
            val retriever = MediaMetadataRetriever()
            try {
                configure(retriever, url, headers)
                val frame = retriever.getFrameAtTime(
                    bucketMs * 1_000L,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                ) ?: return@withContext null
                val scaled = scale(frame)
                cache.put(key, scaled)
                scaled
            } catch (_: Exception) {
                null
            } finally {
                runCatching { retriever.release() }
            }
        }

    private fun configure(retriever: MediaMetadataRetriever, url: String, headers: Map<String, String>) {
        when {
            url.startsWith("http://") || url.startsWith("https://") ->
                retriever.setDataSource(url, headers)
            url.startsWith("content://") ->
                retriever.setDataSource(context, Uri.parse(url))
            url.startsWith("file://") ->
                retriever.setDataSource(Uri.parse(url).path ?: url.removePrefix("file://"))
            else -> retriever.setDataSource(url)
        }
    }

    private fun scale(frame: Bitmap): Bitmap {
        if (frame.width <= TARGET_WIDTH_PX) return frame
        val targetHeight = (frame.height.toFloat() * TARGET_WIDTH_PX / frame.width)
            .toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(frame, TARGET_WIDTH_PX, targetHeight, true)
    }

    private companion object {
        const val BUCKET_MS = 5_000L
        const val TARGET_WIDTH_PX = 320
    }
}
