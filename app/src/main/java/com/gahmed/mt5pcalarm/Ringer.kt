package com.gahmed.mt5pcalarm

import android.app.Notification
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Rings the phone's alarm sound on the alarm stream, so silent/vibrate mode doesn't mute it, until
 * the user stops it or the ring time runs out. An alert that arrives while it rings keeps it
 * ringing. [LinkService] is a foreground service the whole time, so Android doesn't cut it short.
 * Everything here runs on the main thread.
 */
object Ringer {

    private val handler = Handler(Looper.getMainLooper())
    private var appContext: Context? = null
    private val cutOff = Runnable { appContext?.let { stop(it) } }
    private var player: MediaPlayer? = null

    /** The built-in siren, for when no ringtone can be played. */
    private var siren: AudioTrack? = null

    /** Covers the whole ring by itself, in case the service (and its wake lock) was stopped. */
    private var ringWake: PowerManager.WakeLock? = null
    private var focusRequest: AudioFocusRequest? = null
    private var vibrator: Vibrator? = null

    /** The newest alert, and how many have come in since the alarm started. */
    private var latest: PcAlert? = null
    private var count = 0

    var isRinging = false
        private set

    private val attributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    fun ring(context: Context, alert: PcAlert, newAlerts: Int = 1) {
        val app = context.applicationContext
        val prefs = Prefs(app)
        appContext = app
        latest = alert
        count = (if (isRinging) count else 0) + newAlerts
        isRinging = true
        Notifier.manager(app).notify(Notifier.ID_RINGING, notification(app))

        // Keeps Android from freezing the app mid-ring if the phone had stopped the service.
        LinkService.start(app)
        stayAwake(app, prefs.ringSeconds * 1000L + 5_000L)
        ensureSound(app)
        if (prefs.vibrate) startVibrating(app)
        handler.removeCallbacks(cutOff)
        handler.postDelayed(cutOff, prefs.ringSeconds * 1000L)
        Events.changed()
    }

    private fun ensureSound(app: Context) {
        if (siren != null) return
        player?.let {
            val playing = try {
                it.isPlaying
            } catch (e: IllegalStateException) {
                false
            }
            if (playing) return
            releasePlayer(app)
        }
        requestFocus(app)
        val created = createPlayer(app)
        if (created != null) {
            try {
                created.setOnErrorListener { failed, _, _ ->
                    if (player === failed) {
                        player = null
                        failed.release()
                        if (isRinging) startSiren(app)
                    }
                    true
                }
                created.start()
                player = created
                return
            } catch (e: Exception) {
                created.release()
            }
        }
        startSiren(app)
    }

    private fun startSiren(app: Context) {
        siren = Siren.start(attributes)
        Diary.add(
            app,
            if (siren != null) "No ringtone could be opened: used the built-in siren"
            else "Couldn't play any alarm sound",
        )
    }

    private fun stayAwake(app: Context, ms: Long) {
        val lock = ringWake ?: app.systemService<PowerManager>()
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mt5pcalarm:ringing")
            .apply { setReferenceCounted(false) }
            .also { ringWake = it }
        lock.acquire(ms)
    }

    fun stop(context: Context) {
        val app = context.applicationContext
        // Even if nothing rings (the app was restarted), a leftover "Stop alarm" notification goes.
        Notifier.manager(app).cancel(Notifier.ID_RINGING)
        if (!isRinging) return
        handler.removeCallbacks(cutOff)
        releasePlayer(app)
        siren?.release()
        siren = null
        ringWake?.let { if (it.isHeld) it.release() }
        dropFocus(app)
        vibrator?.cancel()
        vibrator = null
        isRinging = false
        count = 0
        Events.changed()
    }

    /** The "Stop alarm" notification for what's ringing now. */
    private fun notification(context: Context): Notification =
        Notifier.ringing(context, latest ?: PcAlert.phoneTest(), count.coerceAtLeast(1))

    fun alarmVolumeIsOff(context: Context): Boolean =
        context.systemService<AudioManager>().getStreamVolume(AudioManager.STREAM_ALARM) == 0

    /** Tries the phone's alarm sound first, then other default sounds, so there is always something to ring. */
    private fun createPlayer(context: Context): MediaPlayer? {
        val candidates = listOfNotNull(
            RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_ALARM),
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM),
            RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_RINGTONE),
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
        )
        for (uri in candidates) {
            val candidate = MediaPlayer()
            try {
                candidate.setAudioAttributes(attributes)
                candidate.setDataSource(context, uri)
                candidate.isLooping = true
                candidate.setWakeMode(context, PowerManager.PARTIAL_WAKE_LOCK)
                candidate.prepare()
                return candidate
            } catch (e: Exception) {
                candidate.release()
            }
        }
        return null
    }

    private fun releasePlayer(context: Context) {
        val current = player ?: return
        player = null
        try {
            current.stop()
        } catch (e: Exception) {
            // Already stopped.
        }
        current.release()
        dropFocus(context)
    }

    private fun dropFocus(context: Context) {
        focusRequest?.let { context.systemService<AudioManager>().abandonAudioFocusRequest(it) }
        focusRequest = null
    }

    /** Pauses music or videos while the alarm rings. */
    private fun requestFocus(context: Context) {
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes)
            .build()
        try {
            context.systemService<AudioManager>().requestAudioFocus(request)
            focusRequest = request
        } catch (e: Exception) {
            // Ring anyway.
        }
    }

    /** Vibrates on and off until stopped, also in silent mode. */
    private fun startVibrating(context: Context) {
        if (vibrator != null) return
        val device = if (Build.VERSION.SDK_INT >= 31) {
            context.systemService<VibratorManager>().defaultVibrator
        } else {
            context.systemService<Vibrator>()
        }
        if (!device.hasVibrator()) return
        val pattern = VibrationEffect.createWaveform(longArrayOf(0L, 800L, 700L), 0)
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                device.vibrate(pattern, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
            } else {
                device.vibrate(pattern, attributes)
            }
            vibrator = device
        } catch (e: Exception) {
            // Ring without vibrating.
        }
    }
}
