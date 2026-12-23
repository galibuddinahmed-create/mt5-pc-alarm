package com.gahmed.mt5pcalarm

import android.annotation.SuppressLint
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
import android.os.PowerManager

/**
 * Always runs, as a foreground service, which is what lets an app keep network access and wake locks in
 * battery saver and Doze: it listens for the PC on the Wi-Fi ([DirectLink]). It keeps the phone's processor
 * awake (the screen stays off), so the Wi-Fi link answers at once. That costs some battery; the owner asked
 * for the alarm to ring no matter what (2026-11-22). Firebase messages ([Push]) don't need it, but it starts
 * again when one comes. Its permanent notification is the app's status.
 */
class LinkService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var awake: PowerManager.WakeLock? = null

    private val ticker = object : Runnable {
        override fun run() {
            keepAwake()
            Watchdog.tick(this@LinkService)
            refresh(this@LinkService)
            handler.postDelayed(this, TICK_MS)
        }
    }

    /** Battery saving starting or ending, the screen coming on, and what decides if the alarm can sound. */
    private val changes = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> {
                    val on = context.systemService<PowerManager>().isPowerSaveMode
                    Diary.add(context, if (on) "Battery saver came on" else "Battery saver went off")
                    DirectLink.ensure(context)
                }
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED,
                Intent.ACTION_SCREEN_ON,
                Intent.ACTION_SCREEN_OFF,
                -> {
                    DirectLink.ensure(context)
                }
                Intent.ACTION_BATTERY_LOW -> Diary.add(context, "Battery low")
            }
            refresh(context)
        }
    }
    private var listening = false
    private var listeningAp = false

    private val apChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            HotspotDetector.onBroadcast(intent)
            ConnectionMonitor.check(context)
            Events.changed()
        }
    }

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
            Diary.add(this, "The service wasn't allowed to start: ${e.javaClass.simpleName}")
            stopSelf()
            return START_NOT_STICKY
        }
        lastShown = content
        keepAwake()
        if (running !== this) {
            running = this
            Diary.add(this, "Listening")
            listenForChanges()
            handler.postDelayed(ticker, TICK_MS)
        }
        val prefs = Prefs(this)
        if (prefs.linkedSince == 0L) prefs.linkedSince = System.currentTimeMillis()
        Net.watch(applicationContext)
        DirectLink.ensure(applicationContext)
        Watchdog.schedule(this)
        return START_STICKY
    }

    /** Swiped out of Recents: some phones kill the app next, so have it started again shortly. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        Watchdog.schedule(this, RESTART_MS)
        super.onTaskRemoved(rootIntent)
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
        if (listeningAp) {
            try {
                unregisterReceiver(apChanges)
            } catch (e: Exception) {
                // Already gone.
            }
            listeningAp = false
        }
        if (running === this) running = null
        lastShown = null
        DirectLink.stop(this)
        awake?.let { if (it.isHeld) it.release() }
        Diary.add(this, "Service stopped; starting it again")
        Watchdog.schedule(this, RESTART_MS)
        super.onDestroy()
    }

    // Held for as long as the service lives, on purpose: see the class comment.
    @SuppressLint("WakelockTimeout")
    private fun keepAwake() {
        val lock = awake ?: systemService<PowerManager>()
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mt5pcalarm:listening")
            .apply { setReferenceCounted(false) }
            .also { awake = it }
        if (!lock.isHeld) lock.acquire()
    }

    private fun listenForChanges() {
        val filter = IntentFilter().apply {
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            addAction(Intent.ACTION_BATTERY_LOW)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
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
            // The tick still checks everything.
        }
        try {
            val apFilter = IntentFilter(HotspotDetector.ACTION_WIFI_AP_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(apChanges, apFilter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(apChanges, apFilter)
            }
            listeningAp = true
        } catch (e: Exception) {
            // Reflection and interface checks still run on each tick.
        }
    }

    companion object {
        private const val TICK_MS = 15_000L
        private const val RESTART_MS = 5_000L

        private var running: LinkService? = null

        /** What the notification shows now, so it's only re-posted when something changed. */
        private var lastShown: Notifier.LinkContent? = null

        val isRunning: Boolean
            get() = running != null

        fun start(context: Context) {
            if (running != null) {
                DirectLink.ensure(context)
                refresh(context)
                return
            }
            try {
                context.startForegroundService(Intent(context, LinkService::class.java))
            } catch (e: Exception) {
                // The one-minute check, or opening the app, tries again.
                Diary.add(context, "Android refused to start the service: ${e.javaClass.simpleName}")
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
