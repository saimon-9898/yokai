package org.skepsun.kototoro.extensions.update

import java.io.File
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

enum class ExtensionEcosystem { JAR, CLOUDSTREAM }

enum class InstallState { STAGED, ACTIVATING, ACTIVE, FAILED, ROLLED_BACK }

data class InstallRecord(
	val ecosystem: ExtensionEcosystem,
	val packageId: String,
	val activeVersion: Long = 0L,
	val activePath: String? = null,
	val activeSha256: String? = null,
	val previousVersion: Long = 0L,
	val previousPath: String? = null,
	val previousSha256: String? = null,
	val state: InstallState = InstallState.ACTIVE,
	val lastError: String? = null,
	val lastFailedVersion: Long = 0L,
	val updatedAt: Long = System.currentTimeMillis(),
)

class InstallLedger(private val file: File) {

	private val lock = Any()

	@Synchronized
	fun get(ecosystem: ExtensionEcosystem, packageId: String): InstallRecord? = synchronized(lock) {
		readAll()[key(ecosystem, packageId)]
	}

	@Synchronized
	fun put(record: InstallRecord): InstallRecord = synchronized(lock) {
		val all = readAll().toMutableMap()
		all[key(record.ecosystem, record.packageId)] = record.copy(updatedAt = System.currentTimeMillis())
		writeAll(all.values.toList())
		all.getValue(key(record.ecosystem, record.packageId))
	}

	@Synchronized
	fun remove(ecosystem: ExtensionEcosystem, packageId: String) = synchronized(lock) {
		val all = readAll().toMutableMap()
		if (all.remove(key(ecosystem, packageId)) != null) {
			writeAll(all.values.toList())
		}
	}

	@Synchronized
	fun list(ecosystem: ExtensionEcosystem): List<InstallRecord> = synchronized(lock) {
		readAll().values.filter { it.ecosystem == ecosystem }.sortedBy { it.packageId }
	}

	@Synchronized
	fun snapshot(): List<InstallRecord> = synchronized(lock) { readAll().values.toList() }

	private fun readAll(): Map<String, InstallRecord> {
		if (!file.isFile) return emptyMap()
		return runCatching {
			val arr = JSONArray(file.readText())
			buildMap {
				for (i in 0 until arr.length()) {
					val r = arr.getJSONObject(i).toRecord()
					put(key(r.ecosystem, r.packageId), r)
				}
			}
		}.getOrElse { emptyMap() }
	}

	private fun writeAll(records: List<InstallRecord>) {
		file.parentFile?.mkdirs()
		val tmp = File(file.parentFile, file.name + ".tmp")
		val payload = JSONArray().apply { records.forEach { put(it.toJson()) } }.toString()
		tmp.writeText(payload)
		fsync(tmp)
		if (!tmp.renameTo(file)) {
			// Fallback for cross-device/rename issues (shouldn't happen on same dir).
			file.writeText(payload)
			fsync(file)
			tmp.delete()
		}
	}

	private fun fsync(target: File) {
		runCatching {
			java.io.FileOutputStream(target, true).fd.sync()
		}
	}

	private companion object {
		fun key(ecosystem: ExtensionEcosystem, packageId: String) = "${ecosystem.name}:$packageId"

		fun InstallRecord.toJson(): JSONObject = JSONObject().apply {
			put("ecosystem", ecosystem.name)
			put("packageId", packageId)
			put("activeVersion", activeVersion)
			put("activePath", activePath)
			put("activeSha256", activeSha256)
			put("previousVersion", previousVersion)
			put("previousPath", previousPath)
			put("previousSha256", previousSha256)
			put("state", state.name)
			put("lastError", lastError)
			put("lastFailedVersion", lastFailedVersion)
			put("updatedAt", updatedAt)
		}

		fun JSONObject.toRecord(): InstallRecord = InstallRecord(
			ecosystem = ExtensionEcosystem.valueOf(getString("ecosystem")),
			packageId = getString("packageId"),
			activeVersion = optLong("activeVersion", 0L),
			activePath = optStringOrNull("activePath"),
			activeSha256 = optStringOrNull("activeSha256"),
			previousVersion = optLong("previousVersion", 0L),
			previousPath = optStringOrNull("previousPath"),
			previousSha256 = optStringOrNull("previousSha256"),
			state = runCatching { InstallState.valueOf(getString("state")) }.getOrDefault(InstallState.ACTIVE),
			lastError = optStringOrNull("lastError"),
			lastFailedVersion = optLong("lastFailedVersion", 0L),
			updatedAt = optLong("updatedAt", 0L),
		)

		fun JSONObject.optStringOrNull(key: String): String? {
			if (!has(key) || isNull(key)) return null
			return optString(key, null)?.takeIf { it.isNotBlank() && it != "null" }
		}
	}
}
