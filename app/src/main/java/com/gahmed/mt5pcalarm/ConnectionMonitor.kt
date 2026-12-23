package com.gahmed.mt5pcalarm

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import java.net.NetworkInterface
import java.util.Collections

enum class HotspotState { ON, OFF, UNKNOWN }

data class HotspotReading(val state: HotspotState, val source: String)

data class MonitorState(
    val armed: Boolean = false,
    val downSince: Long = 0L,
    val alerted: Boolean = false,
)

data class MonitorStep(
    val state: MonitorState,
    val shouldRing: Boolean,
)

/** Pure state machine for drop alarms, kept free of Android so it can be unit-tested. */
object ConnectionMonitorRules {

    fun step(
        enabled: Boolean,
        isUp: Boolean,
        isDown: Boolean,
        now: Long,
        delayMs: Long,
        requireSeenUpFirst: Boolean,
        current: MonitorState,
    ): MonitorStep {
        if (!enabled) return MonitorStep(MonitorState(), shouldRing = false)
        if (isUp) return MonitorStep(MonitorState(armed = true, downSince = 0L, alerted = false), shouldRing = false)
        if (!isDown) return MonitorStep(current, shouldRing = false)
        if (requireSeenUpFirst && !current.armed) return MonitorStep(current, shouldRing = false)
        if (current.alerted) return MonitorStep(current, shouldRing = false)

        val downSince = if (current.downSince in 1..now) current.downSince else now
        val ready = now - downSince >= delayMs.coerceAtLeast(0L)
        return MonitorStep(
            state = MonitorState(armed = true, downSince = downSince, alerted = ready),
            shouldRing = ready,
        )
    }

    fun isApInterfaceName(name: String): Boolean {
        val n = name.lowercase()
        return n == "ap" ||
            n.startsWith("ap0") ||
            n.startsWith("ap1") ||
            n.startsWith("ap_") ||
            n.startsWith("swlan") ||
            n.startsWith("softap") ||
            n.startsWith("hotspot") ||
            (n.startsWith("wlan") && n.length > 4 && n[4] in '1'..'9')
    }

    /** Maps Android's WifiManager AP state integers (10..14) to [HotspotState]. */
    fun stateFromWifiApInt(value: Int): HotspotState = when (value) {
        13 -> HotspotState.ON // WIFI_AP_STATE_ENABLED
        11, 14 -> HotspotState.OFF // WIFI_AP_STATE_DISABLED / FAILED
        else -> HotspotState.UNKNOWN // 10=DISABLING, 12=ENABLING, or unknown
    }
}

/**
 * Best-effort detection of whether the phone's Wi-Fi hotspot (SoftAP) is on. Modern Android marks the
 * official hotspot APIs as hidden/system-only, so this tries:
 * 1. WifiManager.getWifiApState() / isWifiApEnabled() via reflection (works on many ROMs/Android versions)
 * 2. The last WIFI_AP_STATE_CHANGED broadcast received while the service was running
 * 3. Active SoftAP network interfaces (ap0, swlan0, softap0, wlan1+, etc.), only reporting OFF via this
 *    fallback if the phone has exposed an AP interface at least once before.
 */
object HotspotDetector {

    const val ACTION_WIFI_AP_STATE_CHANGED = "android.net.wifi.WIFI_AP_STATE_CHANGED"
    private const val EXTRA_WIFI_AP_STATE = "wifi_state"

    @Volatile
    private var lastBroadcastState: HotspotState = HotspotState.UNKNOWN

    @Volatile
    private var lastBroadcastAt: Long = 0L

    fun onBroadcast(intent: Intent) {
        if (intent.action != ACTION_WIFI_AP_STATE_CHANGED) return
        val raw = intent.getIntExtra(EXTRA_WIFI_AP_STATE, -1)
        val state = ConnectionMonitorRules.stateFromWifiApInt(raw)
        lastBroadcastState = state
        lastBroadcastAt = System.currentTimeMillis()
    }

    fun read(context: Context): HotspotReading {
        val app = context.applicationContext
        val prefs = Prefs(app)

        // 1. Reflection on WifiManager (system API on AOSP, still accessible on many vendor ROMs).
        tryReflection(app)?.let { return it }

        // 2. Last WIFI_AP_STATE_CHANGED broadcast seen by LinkService.
        if (lastBroadcastAt > 0L && lastBroadcastState != HotspotState.UNKNOWN) {
            return HotspotReading(lastBroadcastState, "system broadcast")
        }

        // 3. Network interface fallback.
        val iface = findActiveApInterface(app)
        if (iface != null) {
            prefs.hotspotInterfaceSeen = true
            return HotspotReading(HotspotState.ON, "interface $iface")
        }
        if (prefs.hotspotInterfaceSeen) {
            return HotspotReading(HotspotState.OFF, "no active hotspot interface")
        }
        return HotspotReading(HotspotState.UNKNOWN, "not exposed by Android")
    }

    private fun tryReflection(context: Context): HotspotReading? {
        val wifi = try {
            context.systemService<WifiManager>()
        } catch (e: Exception) {
            return null
        }
        try {
            val method = wifi.javaClass.getMethod("getWifiApState")
            val state = method.invoke(wifi) as? Int
            if (state != null) {
                return HotspotReading(ConnectionMonitorRules.stateFromWifiApInt(state), "system API")
            }
        } catch (e: Exception) {
            // Try boolean method next.
        }
        try {
            val method = wifi.javaClass.getMethod("isWifiApEnabled")
            val enabled = method.invoke(wifi) as? Boolean
            if (enabled != null) {
                return HotspotReading(if (enabled) HotspotState.ON else HotspotState.OFF, "system API")
            }
        } catch (e: Exception) {
            // Blocked or absent on this Android build.
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun findActiveApInterface(context: Context): String? {
        val clientIfaces = try {
            val cm = context.systemService<ConnectivityManager>()
            cm.allNetworks.mapNotNull { network ->
                val caps = cm.getNetworkCapabilities(network) ?: return@mapNotNull null
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return@mapNotNull null
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                ) return@mapNotNull null
                cm.getLinkProperties(network)?.interfaceName?.lowercase()
            }.toSet()
        } catch (e: Exception) {
            emptySet()
        }
        return try {
            val list = NetworkInterface.getNetworkInterfaces() ?: return null
            Collections.list(list).firstOrNull { intf ->
                val name = intf.name ?: return@firstOrNull false
                intf.isUp && !intf.isLoopback && name.lowercase() !in clientIfaces &&
                    ConnectionMonitorRules.isApInterfaceName(name)
            }?.name
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * Watches the phone's hotspot state (best-effort) and the direct Wi-Fi link to the PC (reliable), and rings
 * the app's alarm once per drop after the configured grace period.
 */
object ConnectionMonitor {

    fun check(context: Context) {
        val app = context.applicationContext
        val prefs = Prefs(app)
        val now = System.currentTimeMillis()
        val delayMs = prefs.monitorDelaySeconds * 1000L

        val hotspotReading = HotspotDetector.read(app)
        val hotspotStep = ConnectionMonitorRules.step(
            enabled = prefs.hotspotAlarmEnabled,
            isUp = hotspotReading.state == HotspotState.ON,
            isDown = hotspotReading.state == HotspotState.OFF,
            now = now,
            delayMs = delayMs,
            requireSeenUpFirst = false,
            current = prefs.hotspotMonitorState,
        )
        prefs.hotspotMonitorState = hotspotStep.state
        if (hotspotStep.shouldRing) {
            trigger(
                app,
                prefs,
                PcAlert(
                    now,
                    "This phone",
                    "Hotspot monitor",
                    "Your phone's hotspot is turned off (${hotspotReading.source}). Turn it back on so your laptop stays connected.",
                ),
                "Hotspot off (${hotspotReading.source})",
            )
        }

        val linked = DirectLink.isLinked()
        val wifiStep = ConnectionMonitorRules.step(
            enabled = prefs.wifiDropAlarmEnabled,
            isUp = linked,
            isDown = !linked,
            now = now,
            delayMs = delayMs,
            requireSeenUpFirst = true,
            current = prefs.wifiDropMonitorState,
        )
        prefs.wifiDropMonitorState = wifiStep.state
        if (wifiStep.shouldRing) {
            trigger(
                app,
                prefs,
                PcAlert(
                    now,
                    "This phone",
                    "Wi-Fi link monitor",
                    "Your phone lost the Wi-Fi link to your PC. Check that your hotspot is on and your laptop is connected.",
                ),
                "PC Wi-Fi link dropped",
            )
        }
    }

    private fun trigger(app: Context, prefs: Prefs, alert: PcAlert, logLabel: String) {
        val outcome = when {
            !prefs.alarmsEnabled -> Outcome.OFF
            prefs.isQuietNow() -> Outcome.QUIET
            else -> Outcome.RANG
        }
        History.add(app, alert, outcome)
        Diary.add(app, "$logLabel: ${outcome.name}")
        if (outcome.rings) Ringer.ring(app, alert)
        Events.changed()
    }

    fun hotspotSummary(context: Context): String {
        val prefs = Prefs(context)
        val reading = HotspotDetector.read(context)
        val stateText = when (reading.state) {
            HotspotState.ON -> "ON (${reading.source})"
            HotspotState.OFF -> "OFF (${reading.source})"
            HotspotState.UNKNOWN -> "can't confirm on this phone (${reading.source})"
        }
        if (!prefs.hotspotAlarmEnabled) return "Off · Detected: $stateText"
        val ms = prefs.hotspotMonitorState
        return when {
            reading.state == HotspotState.ON -> "Watching · Hotspot is $stateText"
            reading.state == HotspotState.UNKNOWN -> "Watching · Hotspot $stateText"
            ms.alerted -> "Hotspot is $stateText · Alarm already rang"
            ms.downSince > 0L -> {
                val left = ((prefs.monitorDelaySeconds * 1000L - (System.currentTimeMillis() - ms.downSince)) / 1000L)
                    .coerceAtLeast(0L)
                "Hotspot is $stateText · Ringing in ${left}s"
            }
            else -> "Watching · Hotspot is $stateText"
        }
    }

    fun wifiDropSummary(context: Context): String {
        val prefs = Prefs(context)
        val linked = DirectLink.isLinked()
        val peer = DirectLink.peer
        val linkText = if (linked && peer != null) "connected ($peer)" else if (linked) "connected" else "not connected"
        if (!prefs.wifiDropAlarmEnabled) return "Off · Link is $linkText"
        val ms = prefs.wifiDropMonitorState
        return when {
            linked -> "Watching · Link is $linkText"
            !ms.armed -> "Waiting for PC to link once (arms automatically)"
            ms.alerted -> "Link dropped · Alarm already rang"
            ms.downSince > 0L -> {
                val left = ((prefs.monitorDelaySeconds * 1000L - (System.currentTimeMillis() - ms.downSince)) / 1000L)
                    .coerceAtLeast(0L)
                "Link dropped · Ringing in ${left}s"
            }
            else -> "Watching · Link is $linkText"
        }
    }
}
