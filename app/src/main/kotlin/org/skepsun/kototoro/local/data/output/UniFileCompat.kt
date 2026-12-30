package org.skepsun.kototoro.local.data.output

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import com.hippo.unifile.UniFile
import okio.Source
import okio.source
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream

/**
 * Opens a SAF-backed [UniFile] for reading, falling back to a direct file-path read.
 *
 * After an uninstall/reinstall with a different signature, files created by the old
 * app UID can be denied when opened through MediaStore-backed document URIs
 * (MediaProvider.checkAccess -> "Can't open InputStream"), even though the persisted
 * SAF tree grant for the folder is valid. The same file is reachable by path when the
 * app holds All-Files/Media access, so try that before giving up. If both fail, the
 * original SAF exception is propagated so the real cause is not hidden.
 */
fun UniFile.openInputStreamCompat(): InputStream {
    try {
        return openInputStream()
    } catch (e: Exception) {
        val path = runCatching { filePath }.getOrNull()
        if (!path.isNullOrBlank()) {
            val direct = File(path)
            if (direct.isFile) {
                return runCatching { direct.inputStream() }.getOrElse { throw e }
            }
        }
        throw e
    }
}

fun UniFile.openInputStreamCompatOrNull(): InputStream? =
    runCatching { openInputStreamCompat() }.getOrNull()

/**
 * Resolves an ExternalStorageProvider document/tree URI on the primary volume to a
 * plain file path, or null for other providers/volumes. Used to bypass MediaStore-backed
 * document opens that are denied ("has no access") for files created by a previous
 * install signature, when the app holds All-Files/Media access.
 */
fun Uri.resolvePrimaryFilePathOrNull(): String? {
    if (scheme != ContentResolver.SCHEME_CONTENT) return null
    if (authority != "com.android.externalstorage.documents") return null
    val docId = runCatching {
        if (DocumentsContract.isTreeUri(this)) {
            DocumentsContract.getTreeDocumentId(this)
        } else {
            DocumentsContract.getDocumentId(this)
        }
    }.getOrNull() ?: return null
    val separator = docId.indexOf(':')
    if (separator < 0) return null
    if (!docId.substring(0, separator).equals("primary", ignoreCase = true)) return null
    val relative = docId.substring(separator + 1)
    return if (relative.isBlank()) "/storage/emulated/0" else "/storage/emulated/0/$relative"
}

/**
 * Rewrites a persisted local cover reference to a directly loadable file URI
 * when it is a primary-volume SAF document/tree URI and the underlying file
 * exists. Persisted SAF covers (e.g. from backup imports) break after an
 * uninstall/reinstall signature change revokes the tree grant: Coil then
 * fails every load and posters stay blank, while the same file loads fine
 * by path. Non-SAF values (http(s), file://) and missing files are unchanged.
 */
fun String.resolveLocalCoverUrl(): String {
    if (!startsWith(ContentResolver.SCHEME_CONTENT + "://")) return this
    val uri = runCatching { Uri.parse(this) }.getOrNull() ?: return this
    val path = uri.resolvePrimaryFilePathOrNull() ?: return this
    val file = File(path)
    if (!file.isFile) return this
    return Uri.fromFile(file).toString()
}

/**
 * Opens [uri] via the resolver, falling back to a direct file-path read for
 * primary-storage documents when the resolver open is denied or returns null
 * (see [resolvePrimaryFilePathOrNull]). The original failure is propagated when
 * the fallback is unavailable or also fails.
 */
fun ContentResolver.openInputStreamCompat(uri: Uri): InputStream {
    var failure: Exception? = null
    try {
        openInputStream(uri)?.let { return it }
    } catch (e: Exception) {
        failure = e
    }
    val path = uri.resolvePrimaryFilePathOrNull()
    if (!path.isNullOrBlank()) {
        val direct = File(path)
        if (direct.isFile) {
            return try {
                direct.inputStream()
            } catch (e: Exception) {
                throw failure ?: e
            }
        }
    }
    throw failure ?: FileNotFoundException("Cannot open $uri")
}

fun ContentResolver.openInputStreamCompatOrNull(uri: Uri): InputStream? =
    runCatching { openInputStreamCompat(uri) }.getOrNull()

fun ContentResolver.openSourceCompat(uri: Uri): Source = openInputStreamCompat(uri).source()

/**
 * Replaces the child named [targetName] of this directory with the bytes of [source] file
 * without destroying the previous copy before the new one is complete (Kotatsu parity:
 * `DownloadIntegrity.replaceFileAtomically`).
 *
 * The source is first streamed to `<targetName>.tmp` *in the same directory* (same volume,
 * so the final move is a rename), then:
 * - file-path roots: atomic same-directory rename via [DownloadIntegrity.replaceFileAtomically];
 * - SAF roots: the old target is deleted only after the tmp copy is fully written, then the
 *   tmp document is renamed into place with [DocumentsContract.renameDocument];
 * - any other provider: falls back to copying the tmp stream over a freshly created target,
 *   still leaving the old target untouched until the tmp copy succeeded.
 *
 * @return the actual stored file name (providers may normalize the requested name).
 */
fun UniFile.replaceChildWithSourceFile(
    source: File,
    targetName: String,
): String {
    val tmpName = "$targetName.tmp"
    findFile(tmpName)?.delete()
    val tmp = createFileOrThrow(tmpName)
    source.inputStream().use { input -> tmp.openOutputStream().use(input::copyTo) }

    fun fallbackCopy(): String {
        val target = createFileOrThrow(targetName)
        tmp.openInputStreamCompat().use { input -> target.openOutputStream().use(input::copyTo) }
        tmp.delete()
        return target.name?.takeIf(String::isNotBlank) ?: targetName
    }

    // File-path roots (incl. app-private and MANAGE_EXTERNAL_STORAGE trees): true atomic rename.
    val parentPath = runCatching { filePath }.getOrNull()
    val tmpPath = runCatching { tmp.filePath }.getOrNull()
    if (parentPath != null && tmpPath != null) {
        val tmpFile = File(tmpPath)
        if (tmpFile.isFile) {
            try {
                DownloadIntegrity.replaceFileAtomically(tmpFile, File(parentPath, targetName))
                return findFile(targetName)?.name?.takeIf(String::isNotBlank) ?: targetName
            } catch (e: Exception) {
                tmpFile.delete()
                throw e
            }
        }
    }

    // SAF roots: delete-then-rename only after the tmp copy is complete. The resolver is
    // fetched lazily inside this branch (rather than passed by callers) so file-path roots —
    // and plain-JVM unit tests built on UniFile.fromFile — never touch the Application singleton.
    val resolver = runCatching {
        com.github.tvbox.osc.base.App.getInstance().contentResolver
    }.getOrNull()
    val renamedName = if (resolver != null) {
        runCatching {
            findFile(targetName)?.delete()
            val renamedUri = DocumentsContract.renameDocument(resolver, tmp.uri, targetName)
                ?: return@runCatching null
            runCatching { DocumentsContract.getDocumentId(renamedUri).substringAfterLast('/') }
                .getOrNull()
        }.getOrNull()
    } else {
        null
    }
    if (renamedName == targetName) {
        return targetName
    }
    if (tmp.exists()) {
        return fallbackCopy()
    }
    return renamedName?.takeIf(String::isNotBlank) ?: targetName
}
