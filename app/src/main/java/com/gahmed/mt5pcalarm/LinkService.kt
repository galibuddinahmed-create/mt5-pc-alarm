package com.gahmed.mt5pcalarm

import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper

/**
 * Always runs (as a foreground service) and holds the connection to the relay, so an alert from the
 * PC arrives within seconds even with the screen off, and Xiaomi's battery saver doesn't freeze the
 * app. Its permanent notification is the app's status: whether it's connected and ready to ring.
 * Rings happen inside this service's process.
 */
class LinkService : Service() {

    private val handler = Handler(Looper.getMainLooper())

    /** Times like "PC checked in 10:42" and quiet hours change with the clock; a dead connection shows up late. */
    private val ticker = object : Runnable {
        override fun run() {
            Relay.checkHealth(this@LinkService)
            refresh(this@LinkService)
            handler.postDelayed(this, TICK_MS)
        }
    }

    /** Things that change whether the alarm can sound, and the screen coming on (so the status is fresh). */
    private val changes = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_ON) Relay.checkHealth(context)
            refresh(context)
        }
    }
    private var listening = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android requires this straight after the start.
        val content = try {
            Notifier.linkContent(this)
        } catch (e: Exception) {
            null
        }
        try {
            startForeground(Notifier.ID_LINK, if (content != null) Notifier.link(this, content) else Notifier.link(this))
        } catch (e: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        lastShown = content
        if (running == null) {
            running = this
            listenForChanges()
            handler.postDelayed(ticker, TICK_MS)
        }
        Relay.start(applicationContext)
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        if (listening) {
            try {
                unregisterReceiver(changes)
            } catch (e: Exception) {
                // Already gone.
            }
            listening = false
        }
        if (running === this) running = null
        lastShown = null
        Relay.stop()
        super.onDestroy()
    }

    private fun listenForChanges() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
            addAction("android.media.VOLUME_CHANGED_ACTION")
            addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
            addAction(NotificationManager.ACTION_NOTIFICATION_POLICY_CHANGED)
            if (Build.VERSION.SDK_INT >= 28) {
                addAction(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED)
                addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(changes, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(changes, filter)
            }
            listening = true
        } catch (e: Exception) {
            // The status still refreshes every minute.
        }
    }

    companion object {
        private const val TICK_MS = 60_000L

        private var running: LinkService? = null

        /** What the notification shows now, so it's only re-posted when something changed. */
        private var lastShown: Notifier.LinkContent? = null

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

        /** Updates the status notification if anything in it changed. Main thread. */
        fun refresh(context: Context) {
            if (running == null) return
            val content = try {
                Notifier.linkContent(context)
            } catch (e: Exception) {
                return
            }
            if (content == lastShown) return
            lastShown = content
            Notifier.manager(context).notify(Notifier.ID_LINK, Notifier.link(context, content))
        }
    }
}
