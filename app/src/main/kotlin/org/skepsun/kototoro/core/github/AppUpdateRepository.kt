package org.skepsun.kototoro.core.github

import android.content.Context
import android.os.Build
import android.os.SystemClock
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.skepsun.kototoro.BuildConfig
import org.skepsun.kototoro.R
import org.skepsun.kototoro.core.network.BaseHttpClient
import org.skepsun.kototoro.core.os.AppValidator
import org.skepsun.kototoro.core.prefs.AppSettings
import org.skepsun.kototoro.parsers.exception.TooManyRequestExceptions
import org.skepsun.kototoro.parsers.util.await
import org.skepsun.kototoro.parsers.util.json.mapJSONNotNull
import org.skepsun.kototoro.parsers.util.parseJsonArray
import org.skepsun.kototoro.parsers.util.runCatchingCancellable
import org.skepsun.kototoro.parsers.util.suspendlazy.getOrNull
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

private const val CONTENT_TYPE_APK = "application/vnd.android.package-archive"
private const val BUILD_TYPE_RELEASE = "release"
private const val ABI_ARM64_V8A = "arm64-v8a"
private const val ABI_ARMEABI_V7A = "armeabi-v7a"
private const val ABI_X86_64 = "x86_64"
private const val ABI_X86 = "x86"
private const val ABI_UNIVERSAL = "universal"
private const val UPDATE_REQUEST_TIMEOUT_SECONDS = 12L

data class AppUpdateSourceProbe(
    val latencyMillis: Long?,
    val isAvailable: Boolean,
)

@Singleton
class AppUpdateRepository @Inject constructor(
    private val appValidator: AppValidator,
    private val settings: AppSettings,
    @BaseHttpClient okHttp: OkHttpClient,
    @ApplicationContext context: Context,
) {

    private val availableUpdate = MutableStateFlow<AppVersion?>(null)
    private val githubRepository = context.getString(R.string.github_updates_repo)
    private val gitcodeRepository = context.getString(R.string.gitcode_updates_repo)
    private val primaryLocale = context.resources.configuration.locales[0]
    private val updateHttp = okHttp.newBuilder()
        .connectTimeout(UPDATE_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(UPDATE_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(UPDATE_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    val defaultSource: AppUpdateSource
        get() = (settings.appUpdateSource?.takeIf { it != AppUpdateSource.GITCODE }
            ?: preferredUpdateSource(primaryLocale))
            .takeIf { it != AppUpdateSource.GITCODE } ?: AppUpdateSource.GITHUB

    val isUpdateAvailable: Boolean
        get() = availableUpdate.value != null

    fun observeAvailableUpdate() = availableUpdate.asStateFlow()

    suspend fun getAvailableVersions(
        source: AppUpdateSource = defaultSource,
    ): List<AppVersion> = if (isUpdateSupported()) fetchAvailableVersions(source) else emptyList()

    suspend fun probeUpdateSources(): Map<AppUpdateSource, AppUpdateSourceProbe> = coroutineScope {
        AppUpdateSource.entries.filter { it != AppUpdateSource.GITCODE }.map { source ->
            async {
                val startedAt = SystemClock.elapsedRealtime()
                val available = try {
                    fetchAvailableVersions(source).isNotEmpty()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                val latency = if (available) SystemClock.elapsedRealtime() - startedAt else null
                source to AppUpdateSourceProbe(latencyMillis = latency, isAvailable = available)
            }
        }.awaitAll().toMap()
    }

    private suspend fun fetchAvailableVersions(source: AppUpdateSource): List<AppVersion> {
        val repository = repositoryFor(source)
        val releasesUrl = when (source) {
            AppUpdateSource.GITHUB -> "https://api.github.com/repos/$repository/releases?page=1&per_page=10"
            AppUpdateSource.GITCODE -> "https://api.gitcode.com/api/v5/repos/$repository/releases?page=1&per_page=10"
        }
        val request = Request.Builder().get().url(releasesUrl).build()
        val releases = updateHttp.newCall(request).await().use { response ->
            if (response.code == 403) {
                val body = response.body.string()
                if (body.contains("API rate limit exceeded", ignoreCase = true)) {
                    throw TooManyRequestExceptions(releasesUrl, 0L)
                }
                throw IllegalStateException("HTTP error 403")
            }
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP error ${response.code}")
            }
            response.parseJsonArray()
        }
        return parseUpdateReleases(releases, source, repository, Build.SUPPORTED_ABIS.asList())
    }

    suspend fun fetchUpdate(
        source: AppUpdateSource = defaultSource,
    ): AppVersion? = withContext(Dispatchers.Default) {
        availableUpdate.value = null
        if (!isUpdateSupported()) {
            return@withContext null
        }
        runCatchingCancellable {
            // Fork channel first: CI publishes debug prereleases to this repo, compared
            // by commit SHA (BuildConfig.GIT_SHA, baked in by CI via -PgitSha). The
            // releases API returns newest first, so index 0 is the latest build.
            val versions = getAvailableVersions(source)
            selectForkDebugUpdate(versions, BuildConfig.GIT_SHA)?.let { return@runCatchingCancellable it }

            val currentVersion = parseVersionId(BuildConfig.VERSION_NAME)
            val available = versions.filter { !it.isDebugBuild }.toMutableList()
            available.sortBy { it.versionId }
            if (currentVersion.variantType.isEmpty() && !settings.isUnstableUpdatesAllowed) {
                available.retainAll { it.versionId.variantType.isEmpty() }
            }

            available.maxByOrNull { it.versionId }?.takeIf { it.versionId > currentVersion }
        }.onFailure {
            it.printStackTrace()
        }.onSuccess {
            availableUpdate.value = it
        }.getOrNull()
    }

    @Suppress("KotlinConstantConditions")
    suspend fun isUpdateSupported(): Boolean {
        // Fork channel: updates come from this repo's own releases (see
        // github_updates_repo), whose APKs share this build's applicationId and
        // install over it. Upstream releases are never queried.
        return true
    }

    private fun repositoryFor(source: AppUpdateSource): String = when (source) {
        AppUpdateSource.GITHUB -> githubRepository
        AppUpdateSource.GITCODE -> gitcodeRepository
    }
}

internal fun preferredUpdateSource(locale: Locale): AppUpdateSource {
    // GitCode route is temporarily disabled due to instability
    return AppUpdateSource.GITHUB
}

internal fun parseUpdateReleases(
    jsonArray: JSONArray,
    source: AppUpdateSource,
    repository: String,
    supportedAbis: List<String>,
): List<AppVersion> = jsonArray.mapJSONNotNull { json ->
    val assets = json.optJSONArray("assets")?.toAssetList().orEmpty()
    if (assets.isEmpty()) {
        return@mapJSONNotNull null
    }
    val apkAsset = assets.findBestAsset(supportedAbis) ?: assets.first()
    val apkUrl = apkAsset.optString("browser_download_url").takeIf { it.isNotBlank() }
        ?: return@mapJSONNotNull null
    val tagName = json.optString("tag_name")
    val body = json.optString("body")
    // Fork CI debug prereleases: tag `debug-<yyyymmdd>-<hhmmss>`, body carries
    // "(commit <full sha>)". Compared by SHA in selectForkDebugUpdate.
    val isDebugBuild = tagName.startsWith("debug-", ignoreCase = true)
    if (isDebugBuild) {
        // Never offer a debug APK built for another ABI (CI publishes arm64-v8a only);
        // an ABI mismatch would fail to install instead of updating in place.
        val assetAbi = apkAsset.detectAssetAbi()
        val normalizedAbis = supportedAbis.mapNotNull { it.normalizeAbi() }
        if (assetAbi != null && assetAbi != ABI_UNIVERSAL && assetAbi !in normalizedAbis) {
            return@mapJSONNotNull null
        }
    }
    val versionName = when {
        isDebugBuild -> tagName.removePrefix("debug-")
        source == AppUpdateSource.GITHUB -> json.optString("name").ifBlank { tagName }.removePrefix("v")
        else -> tagName.toVersionName()
    }
    val releaseUrl = when (source) {
        AppUpdateSource.GITHUB -> json.optString("html_url")
        AppUpdateSource.GITCODE -> "https://gitcode.com/$repository/releases/$tagName"
    }
    AppVersion(
        id = json.optLong("id", tagName.hashCode().toLong() and 0xffffffffL),
        url = releaseUrl,
        name = versionName,
        apkSize = apkAsset.optLong("size", 0L),
        apkUrl = apkUrl,
        description = body,
        source = source,
        commitSha = if (isDebugBuild) DEBUG_COMMIT_SHA.find(body)?.groupValues?.get(1)?.lowercase() else null,
        isDebugBuild = isDebugBuild,
    )
}

private val DEBUG_COMMIT_SHA = Regex("""commit\s+([0-9a-fA-F]{7,40})""")

/**
 * Latest fork CI debug build (releases are listed newest first), offered only when it
 * was built from a different commit than the running app. An app built without a baked
 * GIT_SHA ("unknown": local/manual builds) is offered the latest debug build so it can
 * move onto the tracked channel; after that, comparisons are exact by SHA.
 */
internal fun selectForkDebugUpdate(versions: List<AppVersion>, currentSha: String): AppVersion? {
    val latestDebug = versions.firstOrNull { it.isDebugBuild } ?: return null
    if (currentSha.isBlank() || currentSha == "unknown") {
        return latestDebug
    }
    return latestDebug.takeIf { !it.commitSha.isNullOrBlank() && it.commitSha != currentSha }
}

private fun parseVersionId(versionName: String): VersionId {
    val normalized = versionName.trim()
    if (normalized.startsWith('n', ignoreCase = true)) {
        val nightlyBuild = normalized.filter { it.isDigit() }.toIntOrNull() ?: 0
        return VersionId(0, 0, nightlyBuild, "n", 0)
    }
    val parts = normalized.substringBeforeLast('-').split('.')
    val variant = normalized.substringAfterLast('-', "")
    return VersionId(
        major = parts.getOrNull(0)?.toIntOrNull() ?: 0,
        minor = parts.getOrNull(1)?.toIntOrNull() ?: 0,
        build = parts.getOrNull(2)?.toIntOrNull() ?: 0,
        variantType = variant.filter(Char::isLetter),
        variantNumber = variant.filter(Char::isDigit).toIntOrNull() ?: 0,
    )
}

private fun String.toVersionName(): String {
    return if (startsWith("nightly-", ignoreCase = true)) {
        "N${filter(Char::isDigit)}"
    } else {
        removePrefix("v")
    }
}

private fun JSONArray.toAssetList(): List<JSONObject> {
    val assetList = ArrayList<JSONObject>(length())
    for (i in 0 until length()) {
        val item = getJSONObject(i)
        if (item.isApkAsset()) {
            assetList += item
        }
    }
    return assetList
}

private fun JSONObject.isApkAsset(): Boolean {
    return optString("content_type") == CONTENT_TYPE_APK ||
        optString("name").endsWith(".apk", ignoreCase = true)
}

private fun List<JSONObject>.findBestAsset(supportedAbis: List<String>): JSONObject? {
    val normalizedAbis = supportedAbis.mapNotNull { it.normalizeAbi() }.distinct()
    for (abi in normalizedAbis) {
        firstOrNull { it.detectAssetAbi() == abi }?.let { return it }
    }
    return firstOrNull { it.detectAssetAbi() == ABI_UNIVERSAL }
        ?: firstOrNull { it.detectAssetAbi() == null }
}

private fun String.normalizeAbi(): String? = when (lowercase()) {
    ABI_ARM64_V8A -> ABI_ARM64_V8A
    ABI_ARMEABI_V7A -> ABI_ARMEABI_V7A
    ABI_X86_64 -> ABI_X86_64
    ABI_X86 -> ABI_X86
    else -> null
}

private fun JSONObject.detectAssetAbi(): String? {
    val name = optString("name").lowercase()
    return when {
        "-$ABI_ARM64_V8A-" in name -> ABI_ARM64_V8A
        "-$ABI_ARMEABI_V7A-" in name -> ABI_ARMEABI_V7A
        "-$ABI_X86_64-" in name -> ABI_X86_64
        "-$ABI_X86-" in name -> ABI_X86
        "-$ABI_UNIVERSAL-" in name -> ABI_UNIVERSAL
        else -> null
    }
}
