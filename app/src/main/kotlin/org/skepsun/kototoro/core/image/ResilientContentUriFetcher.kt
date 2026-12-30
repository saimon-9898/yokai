package org.skepsun.kototoro.core.image

import android.content.Context
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.system.ErrnoException
import android.system.OsConstants
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import coil3.Uri as CoilUri
import android.net.Uri as AndroidUri
import okio.buffer
import okio.source
import java.io.File
import java.io.FileInputStream
import java.io.IOException

/**
 * Fallback fetcher for local content/file URIs when the platform ContentResolver denies access
 * (e.g. SAF/media-provider URI permission mismatches). Resolves to a direct file path when possible.
 */
class ResilientContentUriFetcher(
	private val uri: AndroidUri,
	private val context: Context,
) : Fetcher {

	override suspend fun fetch(): FetchResult {
		// Fast path: direct file URI
		if (uri.scheme == "file") {
			val file = File(requireNotNull(uri.path) { "File URI has no path: $uri" })
			return fileResult(file)
		}
		// Try normal content resolver first
		try {
			val input = context.contentResolver.openInputStream(uri)
			if (input != null) {
				return SourceFetchResult(
					source = ImageSource(source = input.source().buffer(), fileSystem = okio.FileSystem.SYSTEM),
					mimeType = context.contentResolver.getType(uri),
					dataSource = DataSource.DISK,
				)
			}
		} catch (e: Exception) {
			if (!isRecoverable(e)) throw e
			// fall through to file resolution
		}
		val file = resolveLocalFile(context, uri)
			?: throw IOException("Cannot open content URI: $uri")
		return fileResult(file)
	}

	private fun fileResult(file: File): FetchResult {
		val stream = FileInputStream(file)
		return SourceFetchResult(
			source = ImageSource(source = stream.source().buffer(), fileSystem = okio.FileSystem.SYSTEM),
			mimeType = context.contentResolver.getType(uri) ?: guessMime(file.name),
			dataSource = DataSource.DISK,
		)
	}

	private fun isRecoverable(e: Exception): Boolean {
		if (e is SecurityException) return true
		if (e is IOException && e.message?.contains("Permission", ignoreCase = true) == true) return true
		val cause = e.cause
		if (cause is SecurityException) return true
		if (cause is ErrnoException && (cause.errno == OsConstants.EACCES || cause.errno == OsConstants.EPERM)) return true
		return false
	}

	private fun guessMime(name: String): String? {
		val ext = name.substringAfterLast('.', "").lowercase()
		return when (ext) {
			"jpg", "jpeg" -> "image/jpeg"
			"png" -> "image/png"
			"webp" -> "image/webp"
			"gif" -> "image/gif"
			"avif" -> "image/avif"
			"jxl" -> "image/jxl"
			"bmp" -> "image/bmp"
			"heic", "heif" -> "image/heic"
			else -> null
		}
	}

	companion object {
		fun resolveLocalFile(context: Context, uri: AndroidUri): File? {
			if (uri.scheme == "file") return uri.path?.let(::File)?.takeIf { it.isFile }
			// MediaStore DATA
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
			// Document ID
			val docId = runCatching {
				when {
					DocumentsContract.isDocumentUri(context, uri) -> DocumentsContract.getDocumentId(uri)
					DocumentsContract.isTreeUri(uri) -> runCatching {
						DocumentsContract.getDocumentId(uri)
					}.getOrNull() ?: uri.lastPathSegment
					uri.authority == "com.android.externalstorage.documents" -> uri.lastPathSegment
					else -> null
				}
			}.getOrNull()
			if (docId != null) {
				val parts = docId.split(":", limit = 2)
				if (parts.size == 2) {
					val base = if (parts[0].equals("primary", true)) "/storage/emulated/0" else "/storage/${parts[0]}"
					val f = File(base, parts[1])
					if (f.isFile) return f
				}
			}
			// Raw path in document URI
			val path = uri.path.orEmpty()
			val marker = "/document/primary:"
			val idx = path.indexOf(marker)
			if (idx >= 0) {
				val f = File("/storage/emulated/0", path.substring(idx + marker.length))
				if (f.isFile) return f
			}
			return null
		}
	}

	class Factory : Fetcher.Factory<CoilUri> {
		override fun create(data: CoilUri, options: Options, imageLoader: ImageLoader): Fetcher? {
			val scheme = data.scheme ?: return null
			if (scheme != "content" && scheme != "file") return null
			// Don't intercept video frame special URIs (handled by VideoFrameFetcher)
			val androidUri = data.toAndroidUri()
			if (androidUri.fragment == VideoFrameFetcher.FRAGMENT) return null
			return ResilientContentUriFetcher(androidUri, options.context)
		}
	}
}

private fun CoilUri.toAndroidUri(): AndroidUri = AndroidUri.parse(toString())
