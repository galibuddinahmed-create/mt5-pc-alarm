package com.gahmed.mt5pcalarm

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock

/**
 * Every 10 minutes, even in deep sleep, checks that the connection service runs and the connection
 * is alive, restarting either if not. If the app still can't connect on two checks in a row while
 * the phone has internet, it posts a "Problem" notification.
 */
object Watchdog {

    private const val PERIOD_MS = 10 * 60_000L

    /** Missed checks in a row before the user is told. */
    private const val CHECKS_BEFORE_WARNING = 2

    fun schedule(context: Context) {
        val am = context.systemService<AlarmManager>()
        val intent = PendingIntent.getBroadcast(
            context, 0, Intent(context, WatchdogReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val at = SystemClock.elapsedRealtime() + PERIOD_MS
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
                // The app still works; it just won't check on itself.
            }
        }
    }

    fun check(context: Context) {
        schedule(context)
        if (!Link.isConfigured) return
        LinkService.start(context)
        Relay.checkHealth(context)
        val prefs = Prefs(context)
        when {
            Relay.state == Relay.State.CONNECTED -> {
                prefs.missedChecks = 0
                Notifier.clearProblem(context)
            }
            !Relay.hasInternet(context) -> prefs.missedChecks = 0 // nothing to fix on the phone
            else -> {
                prefs.missedChecks += 1
                Relay.reconnectNow()
                if (prefs.missedChecks >= CHECKS_BEFORE_WARNING) {
                    Notifier.postProblem(
                        context,
                        "MT5 PC Alarm isn't connected",
                        "The phone has internet but can't stay connected, so alerts from your PC may not ring. " +
                            "Tap to open the app, then check the Phone setup guide.",
                    )
                }
            }
        }
    }
}
