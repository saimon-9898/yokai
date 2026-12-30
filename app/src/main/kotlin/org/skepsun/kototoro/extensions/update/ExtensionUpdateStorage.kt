package org.skepsun.kototoro.extensions.update

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

object ExtensionUpdateStorage {

	fun ensureDir(dir: File): File = dir.apply { mkdirs() }

	fun stageFile(source: File, stagingDir: File, targetName: String): File {
		ensureDir(stagingDir)
		val staged = File(stagingDir, targetName)
		val tmp = File(stagingDir, "$targetName.tmp")
		source.copyTo(tmp, overwrite = true)
		fsync(tmp)
		if (!tmp.renameTo(staged)) {
			source.copyTo(staged, overwrite = true)
			fsync(staged)
			tmp.delete()
		}
		return staged
	}

	fun commitStaged(staged: File, storeDir: File, targetName: String): File {
		ensureDir(storeDir)
		val target = File(storeDir, targetName)
		val tmp = File(storeDir, "$targetName.tmp")
		staged.copyTo(tmp, overwrite = true)
		fsync(tmp)
		if (!tmp.renameTo(target)) {
			staged.copyTo(target, overwrite = true)
			fsync(target)
			tmp.delete()
		}
		if (staged.exists()) staged.delete()
		return target
	}

	fun copyTo(source: File, target: File) {
		target.parentFile?.mkdirs()
		val tmp = File(target.parentFile, target.name + ".tmp")
		source.copyTo(tmp, overwrite = true)
		fsync(tmp)
		if (!tmp.renameTo(target)) {
			source.copyTo(target, overwrite = true)
			fsync(target)
			tmp.delete()
		}
	}

	fun fsync(file: File) {
		runCatching { FileOutputStream(file, true).fd.sync() }
	}

	fun sha256(file: File): String {
		val digest = MessageDigest.getInstance("SHA-256")
		FileInputStream(file).use { input ->
			val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
			while (true) {
				val read = input.read(buffer)
				if (read < 0) break
				digest.update(buffer, 0, read)
			}
		}
		return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
	}

	fun quarantine(source: File, quarantineDir: File, reason: String): File? {
		if (!source.isFile) return null
		ensureDir(quarantineDir)
		val safeReason = reason.take(40).replace(Regex("[^A-Za-z0-9._-]"), "_")
		val target = File(quarantineDir, "${source.nameWithoutExtension}-$safeReason-${System.currentTimeMillis()}.${source.extension.ifEmpty { "bin" }}")
		return runCatching {
			copyTo(source, target)
			source.delete()
			target
		}.getOrNull()
	}

	fun pruneOldVersions(storeDir: File, keep: Set<String>) {
		val files = storeDir.listFiles()?.filter { it.isFile } ?: return
		for (file in files) {
			if (file.name !in keep) {
				runCatching { file.delete() }
			}
		}
	}
}
