package com.gahmed.mt5pcalarm

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalTime

/** Everything the app remembers between launches. */
class Prefs(context: Context) {

    val sp: SharedPreferences =
        Storage.of(context).getSharedPreferences(FILE, Context.MODE_PRIVATE)

    // --- Settings -----------------------------------------------------------------------

    /** Master switch: when off, alerts are still listed but nothing rings. */
    var alarmsEnabled: Boolean
        get() = sp.getBoolean(K_ALARMS, true)
        set(value) = sp.edit().putBoolean(K_ALARMS, value).apply()
    /** How long an alarm rings if nobody stops it. */
    var ringSeconds: Int
        get() = sp.getInt(K_RING_SECONDS, 300)
        set(value) = sp.edit().putInt(K_RING_SECONDS, value).apply()
    var vibrate: Boolean
        get() = sp.getBoolean(K_VIBRATE, true)
        set(value) = sp.edit().putBoolean(K_VIBRATE, value).apply()
    /** Off by default: trading alerts ring day and night unless the user sets quiet hours. */
    var quietEnabled: Boolean
        get() = sp.getBoolean(K_QUIET, false)
        set(value) = sp.edit().putBoolean(K_QUIET, value).apply()
    /** Minutes after midnight, on the phone's clock. */
    var quietStart: Int
        get() = sp.getInt(K_QUIET_START, 22 * 60)
        set(value) = sp.edit().putInt(K_QUIET_START, value).apply()
    var quietEnd: Int
        get() = sp.getInt(K_QUIET_END, 7 * 60)
        set(value) = sp.edit().putInt(K_QUIET_END, value).apply()
    var setupDone: Boolean
        get() = sp.getBoolean(K_SETUP_DONE, false)
        set(value) = sp.edit().putBoolean(K_SETUP_DONE, value).apply()
    var notificationPermissionAsked: Boolean
        get() = sp.getBoolean(K_NOTIF_ASKED, false)
        set(value) = sp.edit().putBoolean(K_NOTIF_ASKED, value).apply()
    var localNetworkAsked: Boolean
        get() = sp.getBoolean(K_LOCAL_NETWORK_ASKED, false)
        set(value) = sp.edit().putBoolean(K_LOCAL_NETWORK_ASKED, value).apply()

    fun isQuietNow(now: LocalTime = LocalTime.now()): Boolean =
        quietEnabled && AlertRules.inQuietHours(quietStart, quietEnd, now)

    // --- MT5 terminals on the PC --------------------------------------------------------

    /** Every MT5 name the PC has mentioned, for the per-MT5 switches in Settings. */
    val knownTerminals: List<String>
        get() = (sp.getStringSet(K_KNOWN_TERMINALS, null).orEmpty()).sorted()

    fun addKnownTerminals(names: Collection<String>) {
        val known = sp.getStringSet(K_KNOWN_TERMINALS, null).orEmpty()
        val added = names.filter { it.isNotBlank() && it !in known }
        if (added.isNotEmpty()) sp.edit().putStringSet(K_KNOWN_TERMINALS, known + added).apply()
    }

    fun isMuted(terminal: String): Boolean = terminal in sp.getStringSet(K_MUTED, null).orEmpty()

    fun setMuted(terminal: String, muted: Boolean) {
        val current = sp.getStringSet(K_MUTED, null).orEmpty()
        sp.edit().putStringSet(K_MUTED, if (muted) current + terminal else current - terminal).apply()
    }

    // --- What the PC last said ----------------------------------------------------------

    /** When the PC last sent anything (relay time, epoch ms). 0 = never. */
    var pcLastSeen: Long
        get() = sp.getLong(K_PC_LAST_SEEN, 0L)
        set(value) = sp.edit().putLong(K_PC_LAST_SEEN, value).apply()

    /** "on", or what the PC said when it went away: "sleep", "shutdown" or "logoff". */
    var pcState: String
        get() = sp.getString(K_PC_STATE, null) ?: "on"
        set(value) = sp.edit().putString(K_PC_STATE, value).apply()

    /** The MT5s in the PC's last check-in, and whether each was open. */
    var pcTerminals: List<TerminalState>
        get() = try {
            val array = JSONArray(sp.getString(K_PC_TERMINALS, null) ?: "[]")
            (0 until array.length()).map {
                val o = array.getJSONObject(it)
                TerminalState(o.optString("name"), o.optBoolean("open"))
            }
        } catch (e: Exception) {
            emptyList()
        }
        set(value) {
            val array = JSONArray()
            value.forEach { array.put(JSONObject().put("name", it.name).put("open", it.open)) }
            sp.edit().putString(K_PC_TERMINALS, array.toString()).apply()
        }

    // --- Bookkeeping --------------------------------------------------------------------

    /** When the app first connected (epoch ms); alerts from before then don't ring. 0 = not yet. */
    var linkedSince: Long
        get() = sp.getLong(K_LINKED_SINCE, 0L)
        set(value) = sp.edit().putLong(K_LINKED_SINCE, value).apply()
    /** Relay time (epoch seconds) of the newest message received, to fetch missed ones after a reconnect. */
    var lastMessageTime: Long
        get() = sp.getLong(K_LAST_MESSAGE_TIME, 0L)
        set(value) {
            sp.edit().putLong(K_LAST_MESSAGE_TIME, value).commit()
        }
    var seenIds: String
        get() = sp.getString(K_SEEN_IDS, null).orEmpty()
        set(value) {
            sp.edit().putString(K_SEEN_IDS, value).commit()
        }
    /** The PC's message ids already acted on, whichever way each came ([Delivery]). */
    var seenMids: String
        get() = sp.getString(K_SEEN_MIDS, null).orEmpty()
        set(value) {
            sp.edit().putString(K_SEEN_MIDS, value).commit()
        }
    /** Subscribed to this phone's Firebase topic (the backup route). */
    var pushSubscribed: Boolean
        get() = sp.getBoolean(K_PUSH_SUBSCRIBED, false)
        set(value) = sp.edit().putBoolean(K_PUSH_SUBSCRIBED, value).apply()
    /** Connection checks in a row that found the app not connected. */
    var missedChecks: Int
        get() = sp.getInt(K_MISSED_CHECKS, 0)
        set(value) = sp.edit().putInt(K_MISSED_CHECKS, value).apply()
    /** JSON list kept by [History]. */
    var history: String
        get() = sp.getString(K_HISTORY, null) ?: "[]"
        set(value) {
            sp.edit().putString(K_HISTORY, value).commit()
        }

    companion object {
        const val FILE = "mt5_pc_alarm"
        val RING_SECONDS = listOf(30, 60, 120, 300, 600, 900)

        private const val K_ALARMS = "alarms_enabled"
        private const val K_RING_SECONDS = "ring_seconds"
        private const val K_VIBRATE = "vibrate"
        private const val K_QUIET = "quiet_enabled"
        private const val K_QUIET_START = "quiet_start"
        private const val K_QUIET_END = "quiet_end"
        // v2: shows the guide once more, for the battery saver steps.
        private const val K_SETUP_DONE = "setup_done_v2"
        private const val K_NOTIF_ASKED = "notification_permission_asked"
        private const val K_LOCAL_NETWORK_ASKED = "local_network_asked"
        private const val K_KNOWN_TERMINALS = "known_terminals"
        private const val K_MUTED = "muted_terminals"
        private const val K_PC_LAST_SEEN = "pc_last_seen"
        private const val K_PC_TERMINALS = "pc_terminals"
        private const val K_PC_STATE = "pc_state"
        private const val K_LINKED_SINCE = "linked_since"
        private const val K_LAST_MESSAGE_TIME = "last_message_time"
        private const val K_SEEN_IDS = "seen_ids"
        private const val K_SEEN_MIDS = "seen_mids"
        private const val K_PUSH_SUBSCRIBED = "push_subscribed"
        private const val K_MISSED_CHECKS = "missed_checks"
        private const val K_HISTORY = "history"
    }
}
