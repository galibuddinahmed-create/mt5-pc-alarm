package com.gahmed.mt5pcalarm

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock

/**
 * The safety net under the connection. An exact alarm every minute, which goes off in battery saver and
 * Doze and starts the app again if the phone killed it, does four things: makes sure the service runs,
 * replaces a dead or stuck stream, fetches alerts by the backup poll, and tells the user if nothing has
 * got through for [CHECKS_BEFORE_WARNING] minutes (whatever the cause, "no internet" included).
 *
 * The service's own 15-second tick ([tick]) does the same middle two, in case the phone delays alarms.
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

    /** The one-minute alarm. [done] is called when the backup poll has finished. */
    fun check(context: Context, done: () -> Unit) {
        schedule(context)
        if (!Link.isConfigured) {
            done()
            return
        }
        Diary.stillAlive(context)
        LinkService.start(context)
        Push.start(context)
        DirectLink.ensure(context)
        Relay.checkHealth(context)
        Relay.poll(context, minGapMs = 20_000L) {
            warnIfCutOff(context)
            done()
        }
    }

    /** The service's tick. */
    fun tick(context: Context) {
        DirectLink.ensure(context)
        Relay.checkHealth(context)
        Relay.poll(context, minGapMs = PERIOD_MS)
    }

    private fun warnIfCutOff(context: Context) {
        val prefs = Prefs(context)
        if (DirectLink.isLinked() || Relay.streamIsFresh() || Relay.backupWorks()) {
            if (prefs.missedChecks >= CHECKS_BEFORE_WARNING) Diary.add(context, "Getting through again")
            if (prefs.missedChecks > 0) prefs.missedChecks = 0
            Notifier.clearProblem(context)
            return
        }
        prefs.missedChecks += 1
        if (prefs.missedChecks < CHECKS_BEFORE_WARNING) return
        if (prefs.missedChecks == CHECKS_BEFORE_WARNING) {
            Diary.add(context, "Cut off for $CHECKS_BEFORE_WARNING min (${Relay.lastError ?: "no answer"})")
        }
        val why = when {
            Relay.isBlocked(context) ->
                "The phone is blocking this app's internet, probably to save battery. Tap, then open the Phone setup guide."
            !Relay.hasInternet(context) ->
                "The phone has no internet. Alerts from your PC will ring when it's back."
            else ->
                "The phone has internet but can't reach the relay. Tap to open the app."
        }
        Notifier.postProblem(context, "MT5 alerts can't reach this phone right now", why)
    }
}
