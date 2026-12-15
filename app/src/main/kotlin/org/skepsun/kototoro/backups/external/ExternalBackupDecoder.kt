package org.skepsun.kototoro.backups.external

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import dagger.hilt.android.qualifiers.ApplicationContext
import okio.BufferedSource
import okio.buffer
import okio.source
import org.skepsun.kototoro.core.util.LibArchiveUtils
import org.skepsun.kototoro.core.util.readEntryBytes
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ExternalBackupDecoder @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    fun decode(uri: Uri, app: ExternalBackupApp): ExternalBackupPayload {
        return when (app) {
            ExternalBackupApp.MIHON, ExternalBackupApp.ANIYOMI -> openBackupSource(uri) { source ->
                decodeMihonOrAniyomiBackup(source, app)
            }
            ExternalBackupApp.VENERA -> {
                val bytes = openBackupSource(uri) { source ->
                    readExternalBackupBytes(source)
                }
                runCatching {
                    decodeVeneraBackup(bytes)
                }.getOrNull()
            }
            ExternalBackupApp.USAGI -> decodeUsagiBackup(uri)
        } ?: throw UnsupportedExternalBackupException("Unsupported ${app.name} backup format")
    }

    /**
     * Reads only the sections the import needs out of the Usagi ZIP, each one bounded by
     * [LibArchiveUtils.DEFAULT_MAX_ENTRY_BYTES] (the 64 MiB limit from #747), then hands the JSON
     * text to the shared [decodeUsagiBackupSections] rules.
     */
    private fun decodeUsagiBackup(uri: Uri): ExternalBackupPayload {
        val inputStream = openBackupInputStream(uri)
        val sections = LinkedHashMap<String, String>()
        try {
            ZipInputStream(inputStream.buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.isDirectory) continue
                    val section = usagiBackupEntryName(entry.name) ?: continue
                    if (section in sections) continue
                    sections[section] = zip.readEntryBytes(
                        path = entry.name,
                        maxBytes = LibArchiveUtils.DEFAULT_MAX_ENTRY_BYTES,
                    ).decodeToString()
                }
            }
        } catch (e: ZipException) {
            throw UnsupportedExternalBackupException("Not a Usagi backup: ${e.message}")
        } finally {
            inputStream.close()
        }
        return decodeUsagiBackupSections(sections)
    }

    /**
     * Opens a shared backup stream. Other apps often share media files without a URI grant
     * (`content://media/...`), which makes the externalstorage provider throw a
     * [SecurityException] on open; resolve those to their real file path and read the file
     * directly when the app otherwise has storage access.
     */
    private fun openBackupInputStream(uri: Uri): InputStream {
        try {
            context.contentResolver.openInputStream(uri)?.let { return it }
        } catch (e: SecurityException) {
            resolveReadableBackupPath(uri)?.let { path ->
                runCatching { return FileInputStream(path) }
            }
            throw IOException(
                "No access to the shared backup file $uri. " +
                    "Grant storage permission or pick the file with the file picker instead.",
                e,
            )
        }
        throw IOException("Unable to open backup file")
    }

    private fun resolveReadableBackupPath(uri: Uri): String? {
        val mediaUri = resolveMediaContentUri(uri) ?: return null
        // Direct query on the file URI first; if the provider refuses that without a grant,
        // look the row up by _id on the primary volume (works with all-files access) and
        // read the file directly instead of through the media provider.
        val path = queryDataColumn(mediaUri)
            ?: mediaIdOf(uri)?.let { mediaId ->
                val base = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                } else {
                    @Suppress("DEPRECATION")
                    MediaStore.Files.getContentUri("external_primary")
                }
                queryDataColumn(base, "${MediaStore.MediaColumns._ID}=?", arrayOf(mediaId))
            }
        return path?.takeIf { File(it).canRead() }
    }

    private fun queryDataColumn(target: Uri, selection: String? = null, args: Array<String>? = null): String? =
        runCatching {
            context.contentResolver.query(
                target,
                arrayOf(MediaStore.MediaColumns.DATA),
                selection,
                args,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()

    private fun mediaIdOf(uri: Uri): String? {
        uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
            ?.let { return it }
        return runCatching { DocumentsContract.getDocumentId(uri).substringAfter(':', "") }
            .getOrNull()?.takeIf { it.isNotEmpty() }
    }

    private fun resolveMediaContentUri(uri: Uri): Uri? {
        if (uri.authority == "com.android.providers.media.documents") {
            val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: return null
            val mediaId = docId.substringAfter(':', docId)
            val base = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                @Suppress("DEPRECATION")
                MediaStore.Files.getContentUri("external_primary")
            }
            return base.buildUpon().appendPath(mediaId).build()
        }
        return uri.takeIf { it.scheme == "content" && it.authority.orEmpty().contains("media") }
    }

    private inline fun <T> openBackupSource(uri: Uri, block: (BufferedSource) -> T): T {
        val inputStream = openBackupInputStream(uri)
        return inputStream.source().buffer().use(block)
    }

    /** Extracts the SQLite files and hands them to the shared [VeneraBackupDecoding] rules. */
    private fun decodeVeneraBackup(bytes: ByteArray): ExternalBackupPayload {
        val backupFile = File.createTempFile("venera_backup", ".venera", context.cacheDir)
        val databaseFiles = LinkedHashMap<String, File>()
        return try {
            backupFile.writeBytes(bytes)
            databaseFiles += extractVeneraDatabases(backupFile)
            if (databaseFiles.isEmpty()) {
                throw UnsupportedExternalBackupException("Unsupported Venera backup format")
            }
            openReadOnly(databaseFiles[VeneraBackupDecoding.FAVORITES_FILE]).use { favorites ->
                openReadOnly(databaseFiles[VeneraBackupDecoding.HISTORY_FILE]).use { history ->
                    VeneraBackupDecoding.decode(favorites?.let(::CursorVeneraDatabase), history?.let(::CursorVeneraDatabase))
                }
            }
        } finally {
            backupFile.delete()
            databaseFiles.values.forEach { it.delete() }
        }
    }

    private fun openReadOnly(file: File?): SQLiteDatabase? =
        file?.let { SQLiteDatabase.openDatabase(it.absolutePath, null, SQLiteDatabase.OPEN_READONLY) }

    private fun extractVeneraDatabases(file: File): Map<String, File> {
        val result = LinkedHashMap<String, File>()
        ZipFile(file).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val name = VeneraBackupDecoding.databaseFileOf(entry.name)
                if (!entry.isDirectory && name != null) {
                    val file = File.createTempFile("venera_$name", ".db", context.cacheDir)
                    zip.getInputStream(entry).use { input ->
                        file.outputStream().use { output -> input.copyTo(output) }
                    }
                    result[name] = file
                }
            }
        }
        return result
    }

    private class CursorVeneraDatabase(private val db: SQLiteDatabase) : VeneraDatabase {
        override fun query(sql: String, args: List<String>): List<Map<String, Any?>> =
            db.rawQuery(sql, args.toTypedArray()).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(cursor.row())
                }
            }

        private fun Cursor.row(): Map<String, Any?> = columnNames.withIndex().associate { (index, name) ->
            name to when (getType(index)) {
                Cursor.FIELD_TYPE_INTEGER -> getLong(index)
                Cursor.FIELD_TYPE_FLOAT -> getDouble(index)
                Cursor.FIELD_TYPE_STRING -> getString(index)
                Cursor.FIELD_TYPE_BLOB -> getBlob(index)
                else -> null
            }
        }
    }
}
