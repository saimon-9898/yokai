package org.skepsun.kototoro.extensions.update

import java.io.File
import kotlin.io.path.createTempDirectory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class JarUpdateFlowTest {

	@Test
	fun `staged upgrade commits active version and keeps previous artifact`() {
		val root = createTempDirectory().toFile()
		val pluginsDir = File(root, "plugins").apply { mkdirs() }
		val stagingDir = File(pluginsDir, ".staging")
		val storeDir = File(pluginsDir, "store")
		val ledger = InstallLedger(File(root, "extensions/install-ledger.json"))

		val v1 = File(root, "v1.jar").apply { writeText("jar-v1") }
		val v1Staged = ExtensionUpdateStorage.stageFile(v1, stagingDir, "pkg-1.jar")
		val v1Stored = ExtensionUpdateStorage.commitStaged(v1Staged, storeDir, "pkg-1.jar")
		ledger.put(
			InstallRecord(
				ecosystem = ExtensionEcosystem.JAR,
				packageId = "pkg",
				activeVersion = 1,
				activePath = v1Stored.absolutePath,
				activeSha256 = ExtensionUpdateStorage.sha256(v1Stored),
				state = InstallState.ACTIVE,
			),
		)

		val v2 = File(root, "v2.jar").apply { writeText("jar-v2") }
		val previous = ledger.get(ExtensionEcosystem.JAR, "pkg")
		val v2Staged = ExtensionUpdateStorage.stageFile(v2, stagingDir, "pkg-2.jar")
		val v2Stored = ExtensionUpdateStorage.commitStaged(v2Staged, storeDir, "pkg-2.jar")
		val candidate = InstallRecord(
			ecosystem = ExtensionEcosystem.JAR,
			packageId = "pkg",
			activeVersion = 2,
			activePath = v2Stored.absolutePath,
			activeSha256 = ExtensionUpdateStorage.sha256(v2Stored),
			previousVersion = previous?.activeVersion ?: 0L,
			previousPath = previous?.activePath,
			previousSha256 = previous?.activeSha256,
			state = InstallState.ACTIVATING,
		)
		ledger.put(candidate)
		// smoke check would run here; simulate success
		ledger.put(candidate.copy(state = InstallState.ACTIVE))

		val active = ledger.get(ExtensionEcosystem.JAR, "pkg")
		assertNotNull(active)
		assertEquals(2, active!!.activeVersion)
		assertEquals(InstallState.ACTIVE, active.state)
		assertEquals(1, active.previousVersion)
		assertTrue(File(active.activePath!!).isFile)
		assertTrue(File(active.previousPath!!).isFile)
		assertEquals("jar-v2", File(active.activePath!!).readText())
		assertEquals("jar-v1", File(active.previousPath!!).readText())
	}

	@Test
	fun `failed smoke check rolls back to previous known-good jar`() {
		val root = createTempDirectory().toFile()
		val pluginsDir = File(root, "plugins").apply { mkdirs() }
		val stagingDir = File(pluginsDir, ".staging")
		val storeDir = File(pluginsDir, "store")
		val quarantineDir = File(pluginsDir, "quarantine")
		val ledger = InstallLedger(File(root, "extensions/install-ledger.json"))

		val good = File(root, "good.jar").apply { writeText("good") }
		val goodStored = ExtensionUpdateStorage.commitStaged(
			ExtensionUpdateStorage.stageFile(good, stagingDir, "pkg-1.jar"), storeDir, "pkg-1.jar",
		)
		val previous = InstallRecord(
			ecosystem = ExtensionEcosystem.JAR,
			packageId = "pkg",
			activeVersion = 1,
			activePath = goodStored.absolutePath,
			activeSha256 = ExtensionUpdateStorage.sha256(goodStored),
			state = InstallState.ACTIVE,
		)
		ledger.put(previous)

		val bad = File(root, "bad.jar").apply { writeText("not-a-real-jar") }
		val badStored = ExtensionUpdateStorage.commitStaged(
			ExtensionUpdateStorage.stageFile(bad, stagingDir, "pkg-2.jar"), storeDir, "pkg-2.jar",
		)
		val candidate = InstallRecord(
			ecosystem = ExtensionEcosystem.JAR,
			packageId = "pkg",
			activeVersion = 2,
			activePath = badStored.absolutePath,
			activeSha256 = ExtensionUpdateStorage.sha256(badStored),
			previousVersion = previous.activeVersion,
			previousPath = previous.activePath,
			previousSha256 = previous.activeSha256,
			state = InstallState.ACTIVATING,
		)
		ledger.put(candidate)

		val smokeError = runCatching {
			// simulate smoke check failure (e.g. classloader/linkage error)
			throw LinkageError("bad dex")
		}.exceptionOrNull()!!
		ExtensionUpdateStorage.quarantine(badStored, quarantineDir, "activate-failed")
		val rolledBack = previous.copy(
			state = InstallState.ROLLED_BACK,
			lastError = smokeError.message,
		)
		ledger.put(rolledBack)

		val active = ledger.get(ExtensionEcosystem.JAR, "pkg")
		assertNotNull(active)
		assertEquals(1, active!!.activeVersion)
		assertEquals(InstallState.ROLLED_BACK, active.state)
		assertEquals("bad dex", active.lastError)
		assertTrue(File(active.activePath!!).isFile)
		assertEquals("good", File(active.activePath!!).readText())
		assertFalse(badStored.exists(), "bad artifact should be quarantined/removed from store")
		assertTrue(quarantineDir.listFiles()?.any { it.readText() == "not-a-real-jar" } == true)
	}

	@Test
	fun `legacy top-level jar is migrated into ledger-managed store`() {
		val root = createTempDirectory().toFile()
		val pluginsDir = File(root, "plugins").apply { mkdirs() }
		val legacy = File(pluginsDir, "oldparser.jar").apply { writeText("legacy-jar") }
		val ledger = InstallLedger(File(root, "extensions/install-ledger.json"))

		val active = JarUpdateResolver.resolveActiveJarFiles(
			pluginDir = pluginsDir,
			ledger = ledger,
			legacyVersionProvider = { 42L },
		)

		assertEquals(1, active.size)
		assertTrue(active.single().isFile)
		assertEquals("legacy-jar", active.single().readText())
		assertFalse(legacy.exists(), "legacy top-level jar should be moved into store")
		assertTrue(active.single().absolutePath.contains("${File.separator}store${File.separator}"))

		val record = ledger.get(ExtensionEcosystem.JAR, "oldparser")
		assertNotNull(record)
		assertEquals(42L, record!!.activeVersion)
		assertEquals(InstallState.ACTIVE, record.state)
		assertNull(record.previousPath)
	}
}
