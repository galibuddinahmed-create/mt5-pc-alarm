package com.gahmed.mt5pcalarm

import android.content.Context

/** Acts on what the PC sent. Runs on the main thread. */
object Inbox {

    fun handle(context: Context, message: PcMessage, relayTime: Long) {
        val prefs = Prefs(context)
        // The PC was on when it sent this.
        if (relayTime > prefs.pcLastSeen) prefs.pcLastSeen = relayTime
        when (message) {
            is PcMessage.Heartbeat -> {
                prefs.pcTerminals = message.terminals
                prefs.addKnownTerminals(message.terminals.map { it.name })
            }
            is PcMessage.Alerts -> handleAlerts(context, prefs, message.alerts)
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
            val outcome = AlertRules.outcome(
                alert, now, prefs.linkedSince, prefs.alarmsEnabled, quiet, prefs.isMuted(alert.terminal),
            )
            History.add(context, alert, outcome)
            if (outcome.rings) {
                ringFor = alert
                ringCount++
            }
        }
        if (ringFor != null) Ringer.ring(context, ringFor, ringCount)
    }
}
