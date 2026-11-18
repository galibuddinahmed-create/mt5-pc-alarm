package com.gahmed.mt5pcalarm

import java.time.LocalTime

/** What happened with an alert from the PC. */
enum class Outcome(val label: String, val rings: Boolean) {
    RANG("⏰ Rang the alarm", true),
    LATE("⏰ Rang late – the phone or PC was offline for a bit", true),
    TOO_OLD("⌛ Didn't ring – it's from before the app connected, or reached the phone over 15 minutes late", false),
    QUIET("🌙 Quiet hours – didn't ring", false),
    OFF("🔕 Alarms switched off – didn't ring", false),
    MUTED("🔕 This MT5 is switched off in Settings – didn't ring", false),
    WITH_OTHERS("↳ Fired at the same moment as an alert below (its “+ more”) – no extra ring", false),
}

/** The rules for when an alert rings, kept free of Android so they can be unit-tested. */
object AlertRules {

    /** An alert older than this when it reaches the phone is listed but doesn't ring. */
    const val MAX_AGE_MS = 15 * 60_000L

    /** Older than this, a ring is marked as late. */
    const val LATE_MS = 2 * 60_000L

    fun outcome(
        alert: PcAlert,
        now: Long,
        /** When the app first connected (epoch ms); older alerts are history, not news. */
        linkedSince: Long,
        alarmsEnabled: Boolean,
        quiet: Boolean,
        muted: Boolean,
    ): Outcome {
        val age = now - alert.time
        return when {
            age > MAX_AGE_MS || alert.time < linkedSince - 60_000L -> Outcome.TOO_OLD
            alert.silent -> Outcome.WITH_OTHERS
            alert.test -> if (age > LATE_MS) Outcome.LATE else Outcome.RANG
            !alarmsEnabled -> Outcome.OFF
            muted -> Outcome.MUTED
            quiet -> Outcome.QUIET
            age > LATE_MS -> Outcome.LATE
            else -> Outcome.RANG
        }
    }

    /**
     * Whether [time] falls within quiet hours from [startMinute] up to [endMinute] (minutes after
     * midnight). The window may run past midnight, e.g. 22:00 to 07:00.
     */
    fun inQuietHours(startMinute: Int, endMinute: Int, time: LocalTime): Boolean {
        if (startMinute == endMinute) return false
        val minute = time.hour * 60 + time.minute
        return if (startMinute < endMinute) {
            minute in startMinute until endMinute
        } else {
            minute >= startMinute || minute < endMinute
        }
    }

    /** The relay may send a message again after a reconnect; remembers recent ids so it rings once. */
    class SeenIds(saved: String, private val max: Int = 200) {
        private val ids = ArrayDeque(saved.split(',').filter { it.isNotBlank() })

        /** True the first time an id is seen. */
        fun add(id: String): Boolean {
            if (id.isBlank() || id in ids) return false
            ids.addLast(id)
            while (ids.size > max) ids.removeFirst()
            return true
        }

        fun serialize(): String = ids.joinToString(",")
    }
}
