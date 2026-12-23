package com.gahmed.mt5pcalarm

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock

/**
 * The safety net. An exact alarm every minute, which goes off in battery saver and Doze and starts the app
 * again if the phone killed it: makes sure the service runs and listens for the PC on the Wi-Fi, keeps
 * trying to set up Firebase until it's ready, and tells the user if neither way could bring an alert for
 * [CHECKS_BEFORE_WARNING] minutes (no Wi-Fi link to the PC, and no internet or no Firebase).
 *
 * The service's own 15-second tick ([tick]) also keeps the Wi-Fi listener running.
 *
 * Deliberately not setAlarmClock: that stops the whole phone entering Doze and takes over the lock
 * screen's "next alarm".
 */
object Watchdog {

    private const val PERIOD_MS = 60_000L
    private const val CHECKS_BEFORE_WARNING = 5

    fun schedule(context: Context, delayMs: Long = PERIOD_MS) {
        val am = context.systemService<AlarmManager>()
        val intent = PendingIntent.getBroadcast(
            context, 0,
            Intent(context, WatchdogReceiver::class.java).addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val at = SystemClock.elapsedRealtime() + delayMs
        try {
            if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, intent)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, intent)
            }
        } catch (e: Exception) {
            try {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, intent)
            } catch (e2: Exception) {
                Diary.add(context, "Couldn't set the one-minute check: ${e2.javaClass.simpleName}")
            }
        }
    }

    /** The one-minute alarm. Main thread. */
    fun check(context: Context) {
        schedule(context)
        if (!Link.isConfigured) return
        Diary.stillAlive(context)
        LinkService.start(context)
        Push.start(context)
        DirectLink.ensure(context)
        ConnectionMonitor.check(context)
        warnIfCutOff(context)
    }

    /** The service's tick. */
    fun tick(context: Context) {
        DirectLink.ensure(context)
        ConnectionMonitor.check(context)
    }

    /** Firebase is set up and Google can reach the phone (Google Play services gets through a block on this app). */
    fun firebaseCanReach(context: Context): Boolean =
        Push.isConfigured && Prefs(context).pushSubscribed && (Net.hasInternet(context) || Net.isBlocked(context))

    private fun warnIfCutOff(context: Context) {
        val prefs = Prefs(context)
        if (DirectLink.isLinked() || firebaseCanReach(context)) {
            if (prefs.missedChecks >= CHECKS_BEFORE_WARNING) Diary.add(context, "Getting through again")
            if (prefs.missedChecks > 0) prefs.missedChecks = 0
            Notifier.clearProblem(context)
            return
        }
        prefs.missedChecks += 1
        if (prefs.missedChecks < CHECKS_BEFORE_WARNING) return
        val noInternet = !Net.hasInternet(context) && !Net.isBlocked(context)
        if (prefs.missedChecks == CHECKS_BEFORE_WARNING) {
            Diary.add(context, "Cut off for $CHECKS_BEFORE_WARNING min (${if (noInternet) "no internet" else "Firebase not ready"})")
        }
        val why = if (noInternet) {
            "The phone has no internet and isn't linked to your PC over Wi-Fi. Alerts from your PC will ring when it's back."
        } else {
            "Google (Firebase) isn't set up on this phone yet, and it isn't linked to your PC over Wi-Fi. Tap to open the app."
        }
        Notifier.postProblem(context, "MT5 alerts can't reach this phone right now", why)
    }
}
