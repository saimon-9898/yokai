package org.skepsun.kototoro.local.data.output

import com.hippo.unifile.UniFile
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
