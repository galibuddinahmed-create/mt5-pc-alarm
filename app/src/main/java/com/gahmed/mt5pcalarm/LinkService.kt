package com.gahmed.mt5pcalarm

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder

/**
 * Always runs (as a foreground service with a small permanent notification) and holds the
 * connection to the relay, so an alert from the PC arrives within seconds even with the screen off,
 * and Xiaomi's battery saver doesn't freeze the app. Rings happen inside this service's process.
 */
class LinkService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android requires this straight after the start.
        try {
            startForeground(Notifier.ID_LINK, Notifier.link(this))
        } catch (e: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        running = this
        Relay.start(applicationContext)
        return START_STICKY
    }

    override fun onDestroy() {
        if (running === this) running = null
        Relay.stop()
        super.onDestroy()
    }

    companion object {
        private var running: LinkService? = null

        val isRunning: Boolean
            get() = running != null

        fun start(context: Context) {
            if (running != null) {
                Relay.start(context)
                refresh(context)
                return
            }
            try {
                context.startForegroundService(Intent(context, LinkService::class.java))
            } catch (e: Exception) {
                // Not allowed from the background right now; the watchdog or opening the app tries again.
            }
        }

        /** Redraws the permanent notification, e.g. after the connection or the PC's status changes. */
        fun refresh(context: Context) {
            if (running == null) return
            Notifier.manager(context).notify(Notifier.ID_LINK, Notifier.link(context))
        }
    }
}
