package org.skepsun.kototoro.core.github

import org.json.JSONArray
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.Locale

class AppUpdateSourceTest {

	@Test
	fun `locales default to GitHub while GitCode route is temporarily disabled`() {
		assertEquals(
			AppUpdateSource.GITHUB,
			preferredUpdateSource(Locale.forLanguageTag("zh-Hans-SG")),
		)
		assertEquals(
			AppUpdateSource.GITHUB,
			preferredUpdateSource(Locale.Builder().setLanguage("en").setRegion("CN").build()),
		)
		assertEquals(
			AppUpdateSource.GITHUB,
			preferredUpdateSource(Locale.US),
		)
	}

	@Test
	fun `update source values remain stable for preferences`() {
		assertEquals("github", AppUpdateSource.GITHUB.value)
		assertEquals("gitcode", AppUpdateSource.GITCODE.value)
		assertEquals(AppUpdateSource.GITHUB, AppUpdateSource.fromValue("github"))
		assertEquals(AppUpdateSource.GITCODE, AppUpdateSource.fromValue("gitcode"))
		assertEquals(null, AppUpdateSource.fromValue("unknown"))
	}

	@Test
	fun `GitCode releases use tag version and select matching ABI`() {
		val releases = JSONArray(
			"""
			[
			  {
			    "tag_name": "v2.0.0",
			    "name": "Kototoro 2.0.0",
			    "body": "Release notes",
			    "assets": [
			      {
			        "name": "Kototoro-2.0.0-x86-release.apk",
			        "browser_download_url": "https://example.test/x86.apk"
			      },
			      {
			        "name": "Kototoro-2.0.0-arm64-v8a-release.apk",
			        "browser_download_url": "https://example.test/arm64.apk"
			      }
			    ]
			  }
			]
			""".trimIndent(),
		)

		val version = parseUpdateReleases(
			jsonArray = releases,
			source = AppUpdateSource.GITCODE,
			repository = "2401_87187946/Kototoro",
			supportedAbis = listOf("arm64-v8a"),
		).single()

		assertEquals("2.0.0", version.name)
		assertEquals(AppUpdateSource.GITCODE, version.source)
		assertEquals("https://example.test/arm64.apk", version.apkUrl)
		assertEquals(0L, version.apkSize)
		assertEquals("https://gitcode.com/2401_87187946/Kototoro/releases/v2.0.0", version.url)
	}

	@Test
	fun `GitCode nightly tag maps to nightly app version`() {
		val releases = JSONArray(
			"""
			[
			  {
			    "tag_name": "nightly-20260816",
			    "assets": [
			      {
			        "name": "Kototoro-N20260816-universal-nightly.apk",
			        "browser_download_url": "https://example.test/nightly.apk"
			      }
			    ]
			  }
			]
			""".trimIndent(),
		)

		val version = parseUpdateReleases(
			jsonArray = releases,
			source = AppUpdateSource.GITCODE,
			repository = "2401_87187946/Kototoro-Nightly",
			supportedAbis = listOf("arm64-v8a"),
		).single()

		assertEquals("N20260816", version.name)
		assertEquals("https://example.test/nightly.apk", version.apkUrl)
	}

	@Test
	fun `fork debug prerelease parses tag date and commit sha`() {
		val sha = "08f4fae0123456789abcdef0123456789abcdef0"
		val releases = JSONArray(
			"""
			[
			  {
			    "tag_name": "debug-20261229-143052",
			    "name": "Yokai debug debug-20261229-143052",
			    "body": "Debug arm64-v8a build of Yokai (commit $sha).",
			    "assets": [
			      {
			        "name": "app-arm64-v8a-debug.apk",
			        "browser_download_url": "https://example.test/app-arm64-v8a-debug.apk"
			      }
			    ]
			  }
			]
			""".trimIndent(),
		)

		val version = parseUpdateReleases(
			jsonArray = releases,
			source = AppUpdateSource.GITHUB,
			repository = "saimon-9898/yokai",
			supportedAbis = listOf("arm64-v8a"),
		).single()

		assertEquals("20261229-143052", version.name)
		assertEquals(true, version.isDebugBuild)
		assertEquals(sha, version.commitSha)
	}

	@Test
	fun `fork debug prerelease for another ABI is not offered`() {
		val releases = JSONArray(
			"""
			[
			  {
			    "tag_name": "debug-20261229-143052",
			    "name": "Yokai debug debug-20261229-143052",
			    "body": "Debug arm64-v8a build (commit 08f4fae0123456789abcdef0123456789abcdef0).",
			    "assets": [
			      {
			        "name": "app-arm64-v8a-debug.apk",
			        "browser_download_url": "https://example.test/app-arm64-v8a-debug.apk"
			      }
			    ]
			  }
			]
			""".trimIndent(),
		)

		val versions = parseUpdateReleases(
			jsonArray = releases,
			source = AppUpdateSource.GITHUB,
			repository = "saimon-9898/yokai",
			supportedAbis = listOf("armeabi-v7a"),
		)

		assertEquals(emptyList<AppVersion>(), versions)
	}

	@Test
	fun `debug update selection compares commit sha against current build`() {
		val latest = AppVersion(
			id = 2L, name = "20261229-143052", url = "https://example.test/r2",
			apkSize = 1L, apkUrl = "https://example.test/a2.apk", description = "",
			commitSha = "newsha0123456789abcdef0123456789abcdef", isDebugBuild = true,
		)
		val older = latest.copy(id = 1L, commitSha = "oldsha0123456789abcdef0123456789abcdef")
		val versions = listOf(latest, older)

		// Newer/different commit than the running build: offer the latest debug build.
		assertEquals(latest, selectForkDebugUpdate(versions, "08f4fae0123456789abcdef0123456789abcdef0"))
		// Running build is already the latest debug build: no (downgrade) offer.
		assertEquals(null, selectForkDebugUpdate(versions, "newsha0123456789abcdef0123456789abcdef"))
		// Builds without a baked sha move onto the tracked channel via the latest build.
		assertEquals(latest, selectForkDebugUpdate(versions, "unknown"))
		// No debug builds at all: nothing to offer from this channel.
		assertEquals(null, selectForkDebugUpdate(listOf(older.copy(isDebugBuild = false)), "unknown"))
	}

}
