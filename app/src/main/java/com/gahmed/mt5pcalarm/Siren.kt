package com.gahmed.mt5pcalarm

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.sin

/**
 * The alarm's own sound, made from numbers: three beeps a second, looping. It needs no file, so it works
 * when no ringtone can be opened (seen on Android 16 as "Couldn't open fd for content://settings/…",
 * which left versions up to 1.0.6 vibrating in silence).
 */
object Siren {

    private const val RATE = 22_050
    private val beepStarts = floatArrayOf(0f, 0.22f, 0.44f)
    private const val BEEP_SECONDS = 0.15f

    /** A looping track, already playing, or null if the phone couldn't make one. */
    fun start(attributes: AudioAttributes): AudioTrack? {
        val samples = oneSecond()
        var track: AudioTrack? = null
        try {
            track = AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(samples.size * 2)
                .build()
            check(track.write(samples, 0, samples.size) == samples.size)
            track.setLoopPoints(0, samples.size, -1)
            track.play()
            return track
        } catch (e: Exception) {
            track?.release()
            return null
        }
    }

    private fun oneSecond(): ShortArray = ShortArray(RATE) { i ->
        val t = i.toFloat() / RATE
        if (beepStarts.any { t >= it && t < it + BEEP_SECONDS }) {
            // Two notes together carry better on a phone speaker than one.
            val wave = 0.55 * sin(2 * PI * 1000 * t) + 0.40 * sin(2 * PI * 2000 * t)
            (wave * Short.MAX_VALUE).toInt().toShort()
        } else {
            0
        }
    }
}
