package com.gahmed.mt5pcalarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.PowerManager

/** "Stop alarm" on the notification, and swiping the notification away. */
class StopAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Ringer.stop(context)
}

/**
 * The one-minute check. Android only keeps the phone awake until onReceive returns, so this holds on
 * until the backup poll has finished (or 8 seconds; a receiver gets 10).
 */
class WatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        app.systemService<PowerManager>()
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mt5pcalarm:check")
            .acquire(20_000L)
        val pending = goAsync()
        var finished = false
        fun finish() {
            if (finished) return
            finished = true
            pending.finish()
        }
        Handler(Looper.getMainLooper()).postDelayed({ finish() }, 8_000L)
        Watchdog.check(app) { finish() }
    }
}

/** After a restart (even before the PIN is typed) or an app update: connect again. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Diary.add(context, "Started by ${intent.action?.substringAfterLast('.')}")
        Watchdog.schedule(context, 5_000L)
        LinkService.start(context)
    }
}
