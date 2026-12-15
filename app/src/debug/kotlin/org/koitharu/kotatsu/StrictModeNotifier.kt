package org.skepsun.kototoro

import android.app.Notification
import android.app.Notification.BigTextStyle
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.StrictMode
import android.os.strictmode.Violation
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.PendingIntentCompat
import androidx.core.content.getSystemService
import androidx.fragment.app.strictmode.FragmentStrictMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import org.skepsun.kototoro.core.util.ShareHelper
import kotlin.math.absoluteValue
import androidx.fragment.app.strictmode.Violation as FragmentViolation

@RequiresApi(Build.VERSION_CODES.P)
class StrictModeNotifier(
	private val context: Context,
) : StrictMode.OnVmViolationListener, StrictMode.OnThreadViolationListener, FragmentStrictMode.OnViolationListener {

	val executor = Dispatchers.Default.asExecutor()

	private val notificationManager by lazy {
		val nm = checkNotNull(context.getSystemService<NotificationManager>())
		val channel = NotificationChannel(
			CHANNEL_ID,
			context.getString(R.string.strict_mode),
			NotificationManager.IMPORTANCE_LOW,
		)
		nm.createNotificationChannel(channel)
		nm
	}

	override fun onVmViolation(v: Violation) = showNotification(v)

	override fun onThreadViolation(v: Violation) {
		// OkHttp tags every SSLContext creation (and trust-root index build) with
		// StrictMode.noteSlowCall("newSSLContext" / "buildTrustRootIndex"). That fires once
		// per OkHttpClient built without an explicit SSLSocketFactory, which normal app and
		// extension code does routinely, so reporting it as a notification is pure noise.
		// Keep it in the log (penaltyLog is still set) but never notify for these two.
		if (v is android.os.strictmode.CustomViolation &&
			v.message in SUPPRESSED_CUSTOM_SLOW_CALLS
		) {
			return
		}
		showNotification(v)
	}

	override fun onViolation(violation: FragmentViolation) = showNotification(violation)

	private fun showNotification(violation: Throwable) {
		// Coalesce repeats of the same violation message: a stable notification id (derived
		// from the message only, not the stack) makes Android replace the previous
		// notification instead of stacking a new one per distinct call site, and the
		// per-message throttle stops a burst of identical violations from re-posting.
		val message = violation.message.orEmpty()
		val now = System.currentTimeMillis()
		val lastPostedAt = lastPostedByMessage[message]
		if (lastPostedAt != null && now - lastPostedAt < NOTIFY_THROTTLE_MS) {
			return
		}
		lastPostedByMessage[message] = now
		val notificationId = notificationIdFor(message)
		runCatching {
			Notification.Builder(context, CHANNEL_ID)
				.setSmallIcon(R.drawable.ic_bug)
				.setContentTitle(context.getString(R.string.strict_mode))
				.setContentText(violation.message)
				.setStyle(
					BigTextStyle()
						.setBigContentTitle(context.getString(R.string.strict_mode))
						.setSummaryText(violation.message)
						.bigText(violation.stackTraceToString()),
				).setShowWhen(true)
				.setContentIntent(
					PendingIntentCompat.getActivity(
						context,
						violation.hashCode(),
						ShareHelper(context).getShareTextIntent(violation.stackTraceToString()),
						0,
						false,
					),
				)
				.setAutoCancel(true)
				.setGroup(CHANNEL_ID)
				.build()
				.let { notificationManager.notify(CHANNEL_ID, notificationId, it) }
		}.onFailure {
			Log.w(TAG, "Unable to show StrictMode notification", it)
		}
	}

	private val lastPostedByMessage = java.util.concurrent.ConcurrentHashMap<String, Long>()

	/** Stable per-message notification id: mask the sign bit so Int.MIN_VALUE cannot slip through. */
	private fun notificationIdFor(message: String): Int =
		(CHANNEL_ID.hashCode() * 31 + message.hashCode()) and Int.MAX_VALUE

	private companion object {
		const val TAG = "StrictModeNotifier"
		const val CHANNEL_ID = "strict_mode"
		const val NOTIFY_THROTTLE_MS = 30_000L
		val SUPPRESSED_CUSTOM_SLOW_CALLS = setOf("newSSLContext", "buildTrustRootIndex")
	}
}
