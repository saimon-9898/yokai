package org.skepsun.kototoro.extensions.update

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.io.File
import java.util.concurrent.TimeUnit
import org.skepsun.kototoro.extensions.install.ExtensionInstallService
import org.skepsun.kototoro.extensions.repo.ExternalExtensionRepoRepository
import org.skepsun.kototoro.extensions.repo.ExtensionRepoService
import org.skepsun.kototoro.extensions.repo.ExternalExtensionType

@HiltWorker
class ExtensionAutoUpdateWorker @AssistedInject constructor(
	@Assisted appContext: Context,
	@Assisted params: WorkerParameters,
	private val repoRepository: ExternalExtensionRepoRepository,
	private val repoService: ExtensionRepoService,
	private val installService: ExtensionInstallService,
	private val settings: org.skepsun.kototoro.core.prefs.AppSettings,
	private val remoteRulePackManager: RemoteRulePackManager,
) : CoroutineWorker(appContext, params) {

	override suspend fun doWork(): Result {
		val rulePackUrl = settings.extensionRulePackUrl
		val rulePackUpdated = ExtensionUpdateDecisions.maybeUpdateRulePack(rulePackUrl) { url ->
			remoteRulePackManager.fetchAndApply(url)
			android.util.Log.i(TAG, "Rule pack updated from $url")
		}
		if (!rulePackUpdated && rulePackUrl.isNotBlank()) {
			android.util.Log.w(TAG, "Rule pack update skipped/failed (non-blocking)")
		}

		val ledger = InstallLedger(File(applicationContext.filesDir, "extensions/install-ledger.json"))
		val targets = ledger.list(ExtensionEcosystem.JAR) + ledger.list(ExtensionEcosystem.CLOUDSTREAM)
		if (targets.isEmpty()) return Result.success()

		val jarRepos = runCatching { repoRepository.getByType(ExternalExtensionType.JAR) }.getOrDefault(emptyList())
		val csRepos = runCatching { repoRepository.getByType(ExternalExtensionType.CLOUDSTREAM) }.getOrDefault(emptyList())

		val availableJar = jarRepos.flatMap { repo ->
			runCatching { repoService.fetchAvailableExtensions(repo) }.getOrDefault(emptyList())
		}
		val availableCs = csRepos.flatMap { repo ->
			runCatching { repoService.fetchAvailableExtensions(repo) }.getOrDefault(emptyList())
		}

		for (record in targets) {
			val available = when (record.ecosystem) {
				ExtensionEcosystem.JAR -> availableJar.firstOrNull { it.pkgName == record.packageId }
				ExtensionEcosystem.CLOUDSTREAM -> availableCs.firstOrNull { it.pkgName == record.packageId }
			} ?: continue

			if (ExtensionUpdateDecisions.shouldSkip(record, available.versionCode)) {
				android.util.Log.i(TAG, "Skipping ${record.packageId} v${available.versionCode}: up-to-date or previously failed/rolled back")
				continue
			}

			runCatching {
				installService.install(available)
			}.onFailure {
				android.util.Log.w(TAG, "Auto-update failed for ${record.packageId}", it)
			}
		}
		return Result.success()
	}

	companion object {
		private const val TAG = "ExtAutoUpdate"

		private const val PERIODIC_TAG = "extensions_auto_update_periodic"
		private const val ONCE_TAG = "extensions_auto_update_once"

		fun schedule(context: Context) {
			val constraints = Constraints.Builder()
				.setRequiredNetworkType(NetworkType.CONNECTED)
				.setRequiresBatteryNotLow(true)
				.build()
			val request = PeriodicWorkRequestBuilder<ExtensionAutoUpdateWorker>(6, TimeUnit.HOURS)
				.addTag(PERIODIC_TAG)
				.setConstraints(constraints)
				.setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.MINUTES)
				.build()
			WorkManager.getInstance(context).enqueueUniquePeriodicWork(
				PERIODIC_TAG,
				ExistingPeriodicWorkPolicy.UPDATE,
				request,
			)
		}

		fun enqueueNow(context: Context) {
			val constraints = Constraints.Builder()
				.setRequiredNetworkType(NetworkType.CONNECTED)
				.build()
			val request = OneTimeWorkRequestBuilder<ExtensionAutoUpdateWorker>()
				.addTag(ONCE_TAG)
				.setConstraints(constraints)
				.build()
			WorkManager.getInstance(context).enqueueUniqueWork(
				ONCE_TAG,
				ExistingWorkPolicy.REPLACE,
				request,
			)
		}
	}
}
