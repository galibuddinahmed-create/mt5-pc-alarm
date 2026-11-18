package com.gahmed.mt5pcalarm

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** The most recent alerts from the PC and what the app did with each, newest first. */
object History {

    private const val MAX_ENTRIES = 60

    class Entry(
        val time: Long,
        val terminal: String,
        val source: String,
        val text: String,
        val test: Boolean,
        val outcome: Outcome,
        /** Further alerts that fired at the same moment (listed separately when their text arrives). */
        val more: Int,
    )

    fun add(context: Context, alert: PcAlert, outcome: Outcome) {
        val prefs = Prefs(context)
        val old = read(prefs)
        val entries = JSONArray()
        entries.put(
            JSONObject()
                .put("time", alert.time)
                .put("terminal", alert.terminal)
                .put("source", alert.source)
                .put("text", alert.text)
                .put("test", alert.test)
                .put("more", alert.more)
                .put("outcome", outcome.name)
        )
        for (i in 0 until minOf(old.length(), MAX_ENTRIES - 1)) entries.put(old.get(i))
        prefs.history = entries.toString()
    }

    fun entries(context: Context): List<Entry> {
        val array = read(Prefs(context))
        return (0 until array.length()).mapNotNull { i ->
            val o = array.optJSONObject(i) ?: return@mapNotNull null
            Entry(
                time = o.optLong("time"),
                terminal = o.optString("terminal"),
                source = o.optString("source"),
                text = o.optString("text"),
                test = o.optBoolean("test"),
                more = o.optInt("more"),
                outcome = Outcome.entries.firstOrNull { it.name == o.optString("outcome") } ?: Outcome.RANG,
            )
        }
    }

    fun clear(context: Context) {
        Prefs(context).history = "[]"
    }

    private fun read(prefs: Prefs): JSONArray = try {
        JSONArray(prefs.history)
    } catch (e: Exception) {
        JSONArray()
    }
}
