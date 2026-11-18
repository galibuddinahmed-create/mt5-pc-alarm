package com.gahmed.mt5pcalarm

import android.content.Context

/** Acts on what the PC sent. Runs on the main thread. */
object Inbox {

    fun handle(context: Context, message: PcMessage, relayTime: Long) {
        val prefs = Prefs(context)
        // Catching up after a reconnect brings older messages first; only the newest says how the PC is now.
        val newest = relayTime >= prefs.pcLastSeen
        if (newest) prefs.pcLastSeen = relayTime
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
        var ringFor: PcAlert? = null
        var ringCount = 0
        for (alert in alerts) {
            // From before the app was first connected (e.g. while it was being installed): not news.
            if (alert.time < prefs.linkedSince - 60_000L) continue
            val outcome = AlertRules.outcome(
                alert, now, prefs.linkedSince, prefs.alarmsEnabled, quiet, prefs.isMuted(alert.terminal),
            )
            History.add(context, alert, outcome)
            if (outcome.rings) {
                ringFor = alert
                ringCount += 1 + alert.more
            }
        }
        if (ringFor != null) Ringer.ring(context, ringFor, ringCount)
    }
}
