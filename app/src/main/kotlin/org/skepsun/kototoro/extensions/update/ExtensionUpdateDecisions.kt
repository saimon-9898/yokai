package org.skepsun.kototoro.extensions.update

object ExtensionUpdateDecisions {
	fun shouldSkip(record: InstallRecord, availableVersionCode: Long): Boolean {
		if (availableVersionCode <= record.activeVersion) return true
		if (record.lastFailedVersion == availableVersionCode && availableVersionCode > 0L) return true
		return false
	}

	suspend fun maybeUpdateRulePack(url: String, fetchAndApply: suspend (String) -> Unit): Boolean {
		if (url.isBlank()) return false
		if (!url.startsWith("https://") && !url.startsWith("http://")) return false
		return runCatching { fetchAndApply(url); true }.getOrDefault(false)
	}
}
