package org.skepsun.kototoro.video.player

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.TransferListener
import java.io.File
import java.io.IOException

/**
 * Wraps [DefaultDataSource] but falls back to a direct file path when a content URI
 * cannot be opened (common for MediaStore/SAF URIs that lack a persisted grant).
 */
class ResilientLocalDataSourceFactory(
	private val context: Context,
	private val delegate: DefaultDataSource.Factory,
) : DataSource.Factory {

	override fun createDataSource(): DataSource {
		return ResilientLocalDataSource(context, delegate.createDataSource())
	}
}

private class ResilientLocalDataSource(
	private val context: Context,
	private val delegate: DataSource,
) : DataSource {

	private var active: DataSource? = null
	private var listener: TransferListener? = null

	override fun addTransferListener(transferListener: TransferListener) {
		listener = transferListener
		delegate.addTransferListener(transferListener)
	}

	@Throws(IOException::class)
	override fun open(dataSpec: DataSpec): Long {
		val uri = dataSpec.uri
		try {
			active = delegate
			return delegate.open(dataSpec)
		} catch (e: Exception) {
			if (!shouldFallback(uri, e)) throw e
			runCatching { delegate.close() }
			val file = resolveLocalFile(context, uri) ?: throw e
			val fileSource = FileDataSource()
			listener?.let { fileSource.addTransferListener(it) }
			active = fileSource
			return fileSource.open(dataSpec.buildUpon().setUri(Uri.fromFile(file)).build())
		}
	}

	override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
		return (active ?: delegate).read(buffer, offset, length)
	}

	override fun getUri(): Uri? = (active ?: delegate).uri

	override fun getResponseHeaders(): Map<String, List<String>> = (active ?: delegate).responseHeaders

	override fun close() {
		runCatching { active?.close() }
		active = null
	}

	private fun shouldFallback(uri: Uri, e: Exception): Boolean {
		val scheme = uri.scheme ?: return false
		if (scheme != "content" && scheme != "file") return false
		return e is SecurityException || e.cause is SecurityException ||
			(e is IOException && e.message?.contains("Permission", ignoreCase = true) == true) ||
			(e.cause is IOException && (e.cause?.message?.contains("Permission", ignoreCase = true) == true))
	}

	private fun resolveLocalFile(context: Context, uri: Uri): File? {
		if (uri.scheme == "file") {
			return uri.path?.let(::File)?.takeIf { it.isFile }
		}
		// Try MediaStore DATA column (works when MANAGE_EXTERNAL_STORAGE / legacy storage granted)
		runCatching {
			context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
				if (c.moveToFirst()) {
					val path = c.getString(0)
					if (!path.isNullOrBlank()) {
						val f = File(path)
						if (f.isFile) return f
					}
				}
			}
		}
		// Try document ID for primary storage: primary:Download/Videos/foo.mp4
		runCatching {
			val docId = when {
				DocumentsContract.isDocumentUri(context, uri) -> DocumentsContract.getDocumentId(uri)
				uri.authority == "com.android.externalstorage.documents" -> uri.lastPathSegment
				else -> null
			} ?: return@runCatching null
			val parts = docId.split(":", limit = 2)
			if (parts.size == 2) {
				val volume = parts[0]
				val rel = parts[1]
				val base = when {
					volume.equals("primary", true) -> "/storage/emulated/0"
					else -> "/storage/$volume"
				}
				val f = File(base, rel)
				if (f.isFile) return f
			}
			null
		}?.let { return it }
		// Try extracting raw path from common document URI shapes
		val path = uri.path.orEmpty()
		val marker = "/document/primary:"
		val idx = path.indexOf(marker)
		if (idx >= 0) {
			val rel = path.substring(idx + marker.length)
			val f = File("/storage/emulated/0", rel)
			if (f.isFile) return f
		}
		return null
	}
}
