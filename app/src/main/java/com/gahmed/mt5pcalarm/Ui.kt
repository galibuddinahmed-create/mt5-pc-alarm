package com.gahmed.mt5pcalarm

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.text.format.DateFormat
import android.view.View
import android.view.WindowInsets
import android.widget.LinearLayout
import android.widget.Toast
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

inline fun <reified T : Any> Context.systemService(): T = getSystemService(T::class.java) as T

fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

fun Context.toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

private val STATUS_PREFIXES = listOf("✅", "⚠️", "⚠", "❌", "⏳", "🌙", "⏰", "⌛", "🔕", "↳")

fun stripLeadingStatusEmoji(text: String): String {
    var s = text.trimStart()
    var changed = true
    while (changed) {
        changed = false
        for (prefix in STATUS_PREFIXES) {
            if (s.startsWith(prefix)) {
                s = s.removePrefix(prefix).trimStart()
                changed = true
                break
            }
        }
    }
    return s
}

fun Context.dividerView(marginHorizontalDp: Int = 0): View = View(this).apply {
    setBackgroundColor(getColor(R.color.divider))
    layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        dp(1).coerceAtLeast(1),
    ).apply {
        val margin = dp(marginHorizontalDp)
        marginStart = margin
        marginEnd = margin
    }
}

fun Context.routeBadge(report: Health.Report): String {
    val first = report.checks.firstOrNull()?.text.orEmpty()
    return when {
        "over Wi-Fi" in first -> "Wi-Fi · Instant"
        "Firebase" in first && "Connecting" !in first -> "Firebase"
        "Connecting" in first -> "Connecting"
        "Waiting for your PC" in first -> "Wi-Fi only"
        "No internet" in first -> "Offline"
        "isn't running" in first -> "Stopped"
        "isn't linked" in first -> "Not linked"
        else -> "Connected"
    }
}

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
