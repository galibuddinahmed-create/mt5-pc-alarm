package com.gahmed.mt5pcalarm

import android.content.Context
import android.os.SystemClock

/** Acts on what the PC sent. Runs on the main thread. */
object Inbox {

    fun handle(context: Context, message: PcMessage, receivedAt: Long) {
        val prefs = Prefs(context)
        // Messages held back while the phone was offline can come after newer ones; only the newest says how the PC is now.
        val newest = receivedAt >= prefs.pcLastSeen
        if (newest) prefs.pcLastSeen = receivedAt
        when (message) {
            is PcMessage.Heartbeat -> {
                prefs.addKnownTerminals(message.terminals.map { it.name })
                if (newest) {
                    prefs.pcTerminals = message.terminals
                    prefs.pcState = message.state
                }
            }
            is PcMessage.Alerts -> {
                if (newest) prefs.pcState = "on"
                handleAlerts(context, prefs, message.alerts)
            }
        }
        Events.changed()
    }

    private fun handleAlerts(context: Context, prefs: Prefs, alerts: List<PcAlert>) {
        prefs.addKnownTerminals(alerts.filter { !it.test }.map { it.terminal })
        val now = System.currentTimeMillis()
        val quiet = prefs.isQuietNow()
        val phoneOnSince = now - SystemClock.elapsedRealtime()
        var ringFor: PcAlert? = null
        var ringCount = 0
        for (alert in alerts) {
            // From before the app was first connected (e.g. while it was being installed): not news.
            if (alert.time < prefs.linkedSince - 60_000L) continue
            val outcome = AlertRules.outcome(
                alert, now, prefs.linkedSince, prefs.alarmsEnabled, quiet, prefs.isMuted(alert.terminal),
                phoneOnSince,
            )
            History.add(context, alert, outcome)
            Diary.add(context, "Alert arrived ${(now - alert.time) / 1000} s after it fired: ${outcome.name}")
            if (outcome.rings) {
                ringFor = alert
                ringCount += 1 + alert.more
            }
        }
        if (ringFor != null) Ringer.ring(context, ringFor, ringCount)
    }
}
