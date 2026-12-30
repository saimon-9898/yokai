package org.skepsun.kototoro.extensions.update

import java.io.File

object JarUpdateResolver {

	/**
	 * Resolves active parser JAR files from the ledger, migrating legacy top-level plugins/<pkg>.jar
	 * files into versioned store entries when no ledger record exists.
	 */
	fun resolveActiveJarFiles(
		pluginDir: File,
		ledger: InstallLedger,
		legacyVersionProvider: (packageId: String) -> Long = { 0L },
	): List<File> {
		val storeDir = File(pluginDir, "store").apply { mkdirs() }
		val legacyJars = pluginDir.listFiles { file -> file.isFile && file.extension.equals("jar", ignoreCase = true) }
			?.sortedBy { it.name.lowercase() }
			.orEmpty()
		val byPackage = ledger.list(ExtensionEcosystem.JAR).associateBy { it.packageId }.toMutableMap()

		for (legacy in legacyJars) {
			val packageId = legacy.nameWithoutExtension
			val existing = byPackage[packageId]
			if (existing != null && existing.activePath != null && File(existing.activePath).isFile) {
				continue
			}
			val version = legacyVersionProvider(packageId)
			val migratedName = "${packageId}-${if (version > 0L) version else "legacy"}.jar"
			val stored = runCatching {
				ExtensionUpdateStorage.commitStaged(
					ExtensionUpdateStorage.stageFile(legacy, File(pluginDir, ".staging"), migratedName),
					storeDir,
					migratedName,
				)
			}.getOrElse { legacy }
			val sha = runCatching { ExtensionUpdateStorage.sha256(stored) }.getOrNull()
			val record = InstallRecord(
				ecosystem = ExtensionEcosystem.JAR,
				packageId = packageId,
				activeVersion = version,
				activePath = stored.absolutePath,
				activeSha256 = sha,
				previousVersion = 0L,
				previousPath = null,
				previousSha256 = null,
				state = InstallState.ACTIVE,
				lastError = null,
			)
			ledger.put(record)
			byPackage[packageId] = record
			if (stored != legacy) {
				runCatching { legacy.delete() }
			}
		}

		return ledger.list(ExtensionEcosystem.JAR)
			.mapNotNull { record -> record.activePath?.let(::File)?.takeIf { it.isFile } }
	}
}
