package org.skepsun.kototoro.core.image

import android.content.ContentResolver
import android.net.Uri
import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import coil3.toAndroidUri
import kotlinx.coroutines.runInterruptible
import okio.Path.Companion.toOkioPath
import okio.Path.Companion.toPath
import okio.Buffer
import okio.FileSystem
import okio.buffer
import okio.openZip
import org.skepsun.kototoro.core.util.ContentZipArchive
import org.skepsun.kototoro.core.util.MimeTypes
import org.skepsun.kototoro.core.util.ext.isZipUri
import org.skepsun.kototoro.core.util.ext.isContentZipUri
import org.skepsun.kototoro.core.util.zip.toZipEntryPath
import coil3.Uri as CoilUri

class CbzFetcher(
    private val uri: Uri,
    private val options: Options,
    private val contentResolver: ContentResolver,
) : Fetcher {

    override suspend fun fetch() = runInterruptible {
        val entryName = requireNotNull(uri.fragment)
        if (uri.isContentZipUri()) {
            val source = Buffer()
            try {
                ContentZipArchive.withEntry(contentResolver, uri) { input -> source.readFrom(input) }
            } catch (e: Exception) {
                // SAF grant revoked by reinstall signature change: read the
                // archive by direct file path instead of the document URI.
                val zipUri = uri.buildUpon().fragment(null).build()
                val file = ResilientContentUriFetcher.resolveLocalFile(options.context, zipUri) ?: throw e
                options.fileSystem.openZip(file.toOkioPath()).use { fs ->
                    fs.source(entryName.toZipEntryPath()).buffer().use { it.readAll(source) }
                }
            }
            return@runInterruptible SourceFetchResult(
                source = ImageSource(source, FileSystem.SYSTEM),
                mimeType = MimeTypes.getMimeTypeFromExtension(entryName)?.toString(),
                dataSource = DataSource.DISK,
            )
        }
        val filePath = (uri.path ?: uri.schemeSpecificPart).toPath()
        val fs = options.fileSystem.openZip(filePath)
        SourceFetchResult(
            source = ImageSource(entryName.toZipEntryPath(), fs),
            mimeType = MimeTypes.getMimeTypeFromExtension(entryName)?.toString(),
            dataSource = DataSource.DISK,
        )
    }

    class Factory : Fetcher.Factory<CoilUri> {

        override fun create(
            data: CoilUri,
            options: Options,
            imageLoader: ImageLoader
        ): Fetcher? {
            val androidUri = data.toAndroidUri()
            return if (androidUri.isZipUri() || androidUri.isContentZipUri()) {
                CbzFetcher(androidUri, options, options.context.contentResolver)
            } else {
                null
            }
        }
    }
}
