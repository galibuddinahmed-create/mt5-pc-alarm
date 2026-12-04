package com.gahmed.mt5pcalarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager

/** "Stop alarm" on the notification, and swiping the notification away. */
class StopAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Ringer.stop(context)
}

/** The one-minute check. A short wake lock covers starting the service and the Wi-Fi listener. */
class WatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        app.systemService<PowerManager>()
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mt5pcalarm:check")
            .acquire(10_000L)
        Watchdog.check(app)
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
