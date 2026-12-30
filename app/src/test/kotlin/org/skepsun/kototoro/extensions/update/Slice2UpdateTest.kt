package org.skepsun.kototoro.extensions.update

import java.io.File
import kotlin.io.path.createTempDirectory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Slice2UpdateTest {

	@Test
	fun `background update skips version already failed or rolled back`() {
		val record = InstallRecord(
			ecosystem = ExtensionEcosystem.JAR,
			packageId = "pkg",
			activeVersion = 10,
			activePath = "/tmp/pkg-10.jar",
			state = InstallState.ROLLED_BACK,
			lastError = "bad dex",
			lastFailedVersion = 11,
		)
		assertTrue(ExtensionUpdateDecisions.shouldSkip(record, availableVersionCode = 11))
		assertTrue(!ExtensionUpdateDecisions.shouldSkip(record, availableVersionCode = 12))
		assertTrue(ExtensionUpdateDecisions.shouldSkip(record.copy(lastFailedVersion = 0), availableVersionCode = 10))
	}

	@Test
	fun `valid remote rule pack updates domain overrides`() {
		val root = createTempDirectory().toFile()
		val manager = RemoteRulePackManager(testContext(root))
		val json = """
			{
			  "version": 1,
			  "generatedAt": "2026-01-01T00:00:00Z",
			  "domainOverrides": {"old.example.com": "new.example.com"},
			  "headerOverrides": {"new.example.com": {"User-Agent": "UA-1"}},
			  "cloudflareHints": {"new.example.com": {"cookie": "cf=1"}},
			  "legadoRuleOverrides": [{"bookSourceUrl":"https://a"}],
			  "tvboxRuleOverrides": []
			}
		""".trimIndent()

		val pack = manager.applyJson(json)

		assertEquals(1, pack.version)
		assertEquals("new.example.com", manager.resolveDomain("old.example.com"))
		assertEquals("UA-1", manager.headersFor("new.example.com")["User-Agent"])
		assertEquals("cf=1", manager.cloudflareHintFor("new.example.com")["cookie"])
	}

	@Test
	fun `malformed remote rule pack fails validation and retains previous snapshot`() {
		val root = createTempDirectory().toFile()
		val manager = RemoteRulePackManager(testContext(root))
		val good = """
			{
			  "version": 1,
			  "domainOverrides": {"old.example.com": "good.example.com"},
			  "headerOverrides": {},
			  "cloudflareHints": {},
			  "legadoRuleOverrides": [],
			  "tvboxRuleOverrides": []
			}
		""".trimIndent()
		manager.applyJson(good)

		val bad = """{"version":2,"domainOverrides":{"old.example.com":123}}"""
		val error = runCatching { manager.applyJson(bad) }.exceptionOrNull()
		assertTrue(error != null)

		// previous snapshot remains active
		assertEquals("good.example.com", manager.resolveDomain("old.example.com"))
		assertEquals(1, manager.getActivePack()!!.version)
	}

	@Test
	fun `manual rollback via install ledger restores previous version`() {
		val root = createTempDirectory().toFile()
		val ledger = InstallLedger(File(root, "extensions/install-ledger.json"))
		val active = InstallRecord(
			ecosystem = ExtensionEcosystem.JAR,
			packageId = "pkg",
			activeVersion = 2,
			activePath = "/tmp/pkg-2.jar",
			activeSha256 = "new",
			previousVersion = 1,
			previousPath = "/tmp/pkg-1.jar",
			previousSha256 = "old",
			state = InstallState.ACTIVE,
		)
		ledger.put(active)

		// simulate ViewModel rollback decision
		val record = ledger.get(ExtensionEcosystem.JAR, "pkg")!!
		val rolled = record.copy(
			activeVersion = record.previousVersion,
			activePath = record.previousPath,
			activeSha256 = record.previousSha256,
			previousVersion = 0L,
			previousPath = null,
			previousSha256 = null,
			state = InstallState.ROLLED_BACK,
			lastError = null,
		)
		ledger.put(rolled)

		val result = ledger.get(ExtensionEcosystem.JAR, "pkg")!!
		assertEquals(1, result.activeVersion)
		assertEquals("/tmp/pkg-1.jar", result.activePath)
		assertEquals(InstallState.ROLLED_BACK, result.state)
		assertNull(result.previousPath)
	}

	@Test
	fun `rule pack update invokes manager when configured and skips when blank`() = kotlinx.coroutines.runBlocking {
		var calls = 0
		val invoked = ExtensionUpdateDecisions.maybeUpdateRulePack("https://example.com/rules.json") {
			calls++
		}
		assertTrue(invoked)
		assertEquals(1, calls)

		val skippedBlank = ExtensionUpdateDecisions.maybeUpdateRulePack("") {
			calls++
		}
		val skippedInvalid = ExtensionUpdateDecisions.maybeUpdateRulePack("ftp://example.com/rules.json") {
			calls++
		}
		assertTrue(!skippedBlank)
		assertTrue(!skippedInvalid)
		assertEquals(1, calls)
	}

	private fun testContext(filesDir: File): android.content.Context {
		// Minimal fake Context for file-based manager tests.
		return io.mockk.mockk<android.content.Context>(relaxed = true).also {
			io.mockk.every { it.filesDir } returns filesDir
			io.mockk.every { it.applicationContext } returns it
		}
	}
}
