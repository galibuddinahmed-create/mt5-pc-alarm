package com.gahmed.mt5pcalarm

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * A short log of what happened to the app on this phone (killed, blocked, frozen, reconnected), each line
 * with the battery state. It's the only way to see what HyperOS did; “Copy diagnostic report” shares it.
 */
object Diary {

    private const val FILE = "mt5_pc_alarm_diary"
    private const val K_LINES = "lines"
    private const val K_ALIVE = "alive_elapsed"
    private const val K_EXIT = "last_exit"
    private const val MAX_LINES = 150

    /** Checks run every minute; a hole this long means the phone didn't let the app run. */
    private const val GAP_MS = 150_000L

    private val stampFormat = DateTimeFormatter.ofPattern("dd MMM HH:mm:ss")

    private fun store(context: Context) =
        Storage.of(context).getSharedPreferences(FILE, Context.MODE_PRIVATE)

    @Synchronized
    fun add(context: Context, event: String, at: Long = System.currentTimeMillis()) {
        try {
            val sp = store(context)
            val lines = sp.getString(K_LINES, null).orEmpty().lines().filter { it.isNotEmpty() }
            // An hour-long outage repeats itself every half minute; one line of that is enough.
            if (lines.lastOrNull()?.endsWith("] $event") == true) return
            val line = "${Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).format(stampFormat)} " +
                "[${powerState(context)}] ${event.replace('\n', ' ')}"
            sp.edit().putString(K_LINES, (lines + line).takeLast(MAX_LINES).joinToString("\n")).apply()
        } catch (e: Exception) {
            // The log must never get in the alarm's way.
        }
    }

    fun text(context: Context): String = store(context).getString(K_LINES, null).orEmpty()

    /** Called by every check: notes when the app wasn't allowed to run. */
    fun stillAlive(context: Context) {
        val sp = store(context)
        val now = SystemClock.elapsedRealtime()
        val before = sp.getLong(K_ALIVE, 0L)
        // A smaller value than before means the phone restarted in between.
        if (before in 1 until now && now - before > GAP_MS) {
            add(context, "The app didn't run for ${(now - before) / 60_000} min")
        }
        sp.edit().putLong(K_ALIVE, now).apply()
    }

    /** On start-up: why Android says the app stopped last time (Android 11+). */
    fun noteLastExit(context: Context) {
        if (Build.VERSION.SDK_INT < 30) return
        try {
            val exit = context.systemService<ActivityManager>()
                .getHistoricalProcessExitReasons(null, 0, 1).firstOrNull() ?: return
            val sp = store(context)
            if (exit.timestamp <= sp.getLong(K_EXIT, 0L)) return
            sp.edit().putLong(K_EXIT, exit.timestamp).apply()
            val reason = when (exit.reason) {
                ApplicationExitInfo.REASON_LOW_MEMORY -> "low memory"
                ApplicationExitInfo.REASON_USER_REQUESTED -> "force-stopped or cleaned"
                ApplicationExitInfo.REASON_USER_STOPPED -> "user stopped"
                ApplicationExitInfo.REASON_SIGNALED -> "killed, signal ${exit.status}"
                ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE -> "crashed"
                ApplicationExitInfo.REASON_ANR -> "not responding"
                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "battery or resource limit"
                else -> "reason ${exit.reason}"
            }
            add(context, "Had been stopped ($reason) ${exit.description.orEmpty()}".trim(), exit.timestamp)
        } catch (e: Exception) {
            // Only extra information.
        }
    }

    private fun powerState(context: Context): String = try {
        val percent = context.systemService<BatteryManager>().getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val power = context.systemService<PowerManager>()
        listOfNotNull(
            "$percent%",
            if (power.isPowerSaveMode) "saver" else null,
            if (power.isDeviceIdleMode) "doze" else null,
        ).joinToString(" ")
    } catch (e: Exception) {
        "?"
    }
}
