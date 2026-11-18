package com.gahmed.mt5pcalarm

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.text.format.DateFormat
import android.view.View
import android.view.WindowInsets
import android.widget.Toast
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

inline fun <reified T : Any> Context.systemService(): T = getSystemService(T::class.java) as T

fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

fun Context.toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

/**
 * Android 15+ draws every app behind the status and navigation bars.
 * Pad the screen's content so nothing hides underneath them.
 */
fun View.padForSystemBars() {
    if (Build.VERSION.SDK_INT < 35) return
    val left = paddingLeft
    val top = paddingTop
    val right = paddingRight
    val bottom = paddingBottom
    setOnApplyWindowInsetsListener { view, insets ->
        val bars = insets.getInsets(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()
        )
        view.setPadding(left + bars.left, top + bars.top, right + bars.right, bottom + bars.bottom)
        insets
    }
    requestApplyInsets()
}

/** Rings the same alarm an MT5 alert would, ignoring quiet hours and the alarms switch. */
fun Activity.ringTestAlarm() {
    if (!Notifier.notificationsAllowed(this)) {
        toast("MT5 PC Alarm's notifications are turned off. Please allow them first.")
        startActivity(Intent(this, SetupActivity::class.java))
        return
    }
    if (Ringer.alarmVolumeIsOff(this)) {
        toast("Your alarm volume is at zero, so the alarm would be silent. Turn it up in your phone's Sound settings.")
        return
    }
    Ringer.ring(this, PcAlert.phoneTest())
    toast("Test alarm ringing – press “Stop alarm” to silence it.")
}

/** Plain-language lines about the connection and the PC, for the main screen and the permanent notification. */
object Status {

    /** The PC checks in every 30 minutes; after this long without one it's probably off or asleep. */
    const val PC_QUIET_MS = 65 * 60_000L

    /** Main-screen status line, and whether all is well. */
    fun connection(context: Context): Pair<String, Boolean> {
        val prefs = Prefs(context)
        return when {
            !Link.isConfigured ->
                "❌ This copy of the app was built without the link to your PC, so it can't receive alerts." to false
            Relay.state == Relay.State.CONNECTED && !prefs.alarmsEnabled ->
                "🔕 Alarms are switched off. Alerts are listed below, but nothing rings." to false
            Relay.state == Relay.State.CONNECTED ->
                "✅ Ready – an MT5 alert on your PC rings this phone." to true
            !Relay.hasInternet(context) ->
                "📵 This phone has no internet. It reconnects by itself, and alerts sent meanwhile still arrive (up to 12 hours)." to false
            else -> "⏳ Connecting…" to false
        }
    }

    /** "💻 PC checked in 10:42 (5 min ago). MT5 open: Fusion Markets, FTMO Global Markets" */
    fun pcLong(context: Context): String {
        val prefs = Prefs(context)
        val seen = prefs.pcLastSeen
        if (seen == 0L) {
            return "💻 Not heard from your PC yet. It checks in when it starts and every 30 minutes, " +
                "so make sure it's on and logged in."
        }
        val ago = System.currentTimeMillis() - seen
        if (ago > PC_QUIET_MS) {
            return "💻 Your PC last checked in ${Times.stamp(context, seen)}. It may be off or asleep – " +
                "alerts only come while it's on."
        }
        val open = prefs.pcTerminals.filter { it.open }.map { it.name }
        val mt5 = if (open.isEmpty()) "No MT5 is open on it." else "MT5 open: ${open.joinToString(", ")}."
        return "💻 Your PC checked in ${Times.stamp(context, seen)} (${minutesAgo(ago)}). $mt5"
    }

    fun pcShort(context: Context): String {
        val prefs = Prefs(context)
        val seen = prefs.pcLastSeen
        if (seen == 0L) return "Not heard from your PC yet"
        if (System.currentTimeMillis() - seen > PC_QUIET_MS) return "PC last checked in ${Times.stamp(context, seen)}"
        val open = prefs.pcTerminals.filter { it.open }.map { it.name }
        return "PC checked in ${Times.stamp(context, seen)} · " +
            if (open.isEmpty()) "no MT5 open" else open.joinToString(", ")
    }

    private fun minutesAgo(ms: Long): String {
        val minutes = (ms / 60_000L).coerceAtLeast(0)
        return when (minutes) {
            0L -> "just now"
            1L -> "1 minute ago"
            else -> "$minutes minutes ago"
        }
    }
}

object Times {

    private fun clockPattern(context: Context) =
        DateTimeFormatter.ofPattern(if (DateFormat.is24HourFormat(context)) "HH:mm" else "h:mm a")

    fun ofDay(context: Context, minuteOfDay: Int): String =
        LocalTime.of(minuteOfDay / 60, minuteOfDay % 60).format(clockPattern(context))

    /** "14:05" today, "Yesterday 14:05", otherwise "Mon 21 Oct 14:05". */
    fun stamp(context: Context, epochMs: Long): String {
        val zone = ZoneId.systemDefault()
        val time = Instant.ofEpochMilli(epochMs).atZone(zone)
        val today = LocalDate.now(zone)
        val clock = time.format(clockPattern(context))
        return when (time.toLocalDate()) {
            today -> clock
            today.minusDays(1) -> "Yesterday $clock"
            else -> time.format(DateTimeFormatter.ofPattern("EEE d MMM")) + " " + clock
        }
    }
}
