package com.gahmed.mt5pcalarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** "Stop alarm" on the notification, and swiping the notification away. */
class StopAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Ringer.stop(context)
}

/** The 10-minute connection check. */
class WatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Watchdog.check(context)
}

/** After a reboot or an app update: connect again and bring back the permanent notification. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Watchdog.schedule(context)
        LinkService.start(context)
    }
}
