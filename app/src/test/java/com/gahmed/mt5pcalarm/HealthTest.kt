package com.gahmed.mt5pcalarm

import com.gahmed.mt5pcalarm.Health.Connection
import com.gahmed.mt5pcalarm.Health.Level
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthTest {

    private val now = 1_800_000_000_000L

    private fun facts(
        connection: Connection = Connection.FIREBASE,
        alarmsEnabled: Boolean = true,
        quietUntil: String? = null,
        alarmVolume: Int = 5,
        dnd: Boolean = false,
        popup: Boolean = true,
        battery: Boolean = true,
        pcAgoMs: Long? = 5 * 60_000L,
        pcState: String = "on",
        open: List<String> = listOf("Fusion Markets"),
        muted: Set<String> = emptySet(),
    ) = Health.Facts(
        connection, alarmsEnabled, quietUntil, alarmVolume, 7, dnd, popup, battery,
        pcLastSeen = if (pcAgoMs == null) 0L else now - pcAgoMs,
        pcState = pcState, openTerminals = open, mutedTerminals = muted, now = now, stamp = { "10:42" },
    )

    @Test
    fun allGoodIsReady() {
        val report = Health.evaluate(facts())
        assertEquals(Level.OK, report.level)
        assertEquals("✅ Ready – MT5 alerts will ring", report.title)
        assertEquals("PC on – checked in 10:42 · MT5 open: Fusion Markets", report.summary)
        assertTrue(report.checks.all { it.level == Level.OK })
        assertTrue(report.hints.isEmpty())
    }

    @Test
    fun noConnectionComesFirst() {
        val report = Health.evaluate(facts(connection = Connection.NO_INTERNET, alarmsEnabled = false, pcAgoMs = null))
        assertEquals(Level.BAD, report.level)
        assertEquals("❌ Not connected – no internet", report.title)
        assertEquals("No internet on this phone", report.summary)
        assertEquals("⏳ Connecting – not ready yet", Health.evaluate(facts(connection = Connection.FIREBASE_STARTING)).title)
        assertEquals("⏳ Connecting – not ready yet", Health.evaluate(facts(connection = Connection.WIFI_ONLY)).title)
        assertEquals("❌ Not connected", Health.evaluate(facts(connection = Connection.STOPPED)).title)
    }

    @Test
    fun alarmThatCantSound() {
        assertEquals("❌ Won't ring – alarms switched off", Health.evaluate(facts(alarmsEnabled = false)).title)
        assertEquals("❌ Won't ring – alarm volume is 0", Health.evaluate(facts(alarmVolume = 0)).title)
        assertEquals("❌ Won't ring – Do Not Disturb", Health.evaluate(facts(dnd = true)).title)
        val quiet = Health.evaluate(facts(quietUntil = "07:00"))
        assertEquals(Level.WARN, quiet.level)
        assertEquals("🌙 Quiet hours until 07:00", quiet.title)
    }

    @Test
    fun pcStates() {
        assertEquals("⚠️ Phone ready – waiting for your PC", Health.evaluate(facts(pcAgoMs = null)).title)
        assertEquals("⚠️ Phone ready – PC asleep", Health.evaluate(facts(pcState = "sleep")).title)
        assertEquals("⚠️ Phone ready – PC shut down", Health.evaluate(facts(pcState = "shutdown")).title)
        assertEquals("⚠️ Phone ready – logged off on PC", Health.evaluate(facts(pcState = "logoff")).title)
        val closed = Health.evaluate(facts(pcState = "closed"))
        assertEquals("⚠️ Phone ready – PC app closed", closed.title)
        assertEquals("MT5 PC Alarm was closed on the PC at 10:42", closed.summary)
        val quiet = Health.evaluate(facts(pcAgoMs = 40 * 60_000L))
        assertEquals("⚠️ Phone ready – PC offline?", quiet.title)
        assertEquals("PC: no check-in since 10:42 – off, asleep or offline?", quiet.summary)
        // A PC that's away says nothing about its MT5s.
        assertTrue(quiet.checks.none { it.text.startsWith("MT5") || it.text.startsWith("No MT5") })
    }

    @Test
    fun mt5State() {
        assertEquals("⚠️ Phone ready – no MT5 open", Health.evaluate(facts(open = emptyList())).title)
        assertEquals(
            "⚠️ Phone ready – MT5 switched off",
            Health.evaluate(facts(muted = setOf("Fusion Markets"))).title,
        )
        assertEquals(Level.OK, Health.evaluate(facts(open = listOf("FTMO", "Fusion Markets"), muted = setOf("FTMO"))).level)
    }

    @Test
    fun softWarningsStillReady() {
        val report = Health.evaluate(facts(popup = false))
        assertEquals(Level.WARN, report.level)
        assertEquals("✅ Ready – 1 warning", report.title)
        assertEquals(1, report.hints.size)
    }

    @Test
    fun batteryOptimisationIsNotCalledReady() {
        val report = Health.evaluate(facts(battery = false))
        assertEquals(Level.BAD, report.level)
        assertEquals("❌ May miss alarms – tap to fix", report.title)
    }

    @Test
    fun firebaseConnection() {
        val report = Health.evaluate(facts(connection = Connection.FIREBASE))
        assertEquals("✅ Ready – MT5 alerts will ring", report.title)
        assertTrue(report.checks.any { it.text.startsWith("Connected through Google (Firebase)") })
        // The connection line says it; no separate Firebase line when not on the Wi-Fi.
        assertTrue(report.checks.none { it.text.startsWith("Backup through Google") })
    }

    @Test
    fun blockedInternetStillGetsFirebase() {
        // Google Play services gets Firebase messages through a block on this app; only the Wi-Fi link is lost.
        val blocked = facts().let {
            Health.Facts(
                it.connection, it.alarmsEnabled, it.quietUntil, it.alarmVolume, it.alarmVolumeMax,
                it.dndBlocksAlarms, it.popupAllowed, it.batteryUnrestricted, it.pcLastSeen, it.pcState,
                it.openTerminals, it.mutedTerminals, it.now, it.stamp, internetBlocked = true, pushReady = true,
            )
        }
        val report = Health.evaluate(blocked)
        assertEquals("✅ Ready – 1 warning", report.title)
        assertEquals(
            listOf("Phone setup guide → Battery saver: No restrictions, and Allow Wi-Fi and mobile data."),
            report.hints,
        )
    }

    @Test
    fun wifiLink() {
        val report = Health.evaluate(facts(connection = Connection.WIFI))
        assertEquals("✅ Ready – MT5 alerts will ring", report.title)
        assertEquals("PC on – linked over Wi-Fi · MT5 open: Fusion Markets", report.summary)
        // Linked over the Wi-Fi means the PC is on, whatever it said before (its goodbye, a missed check-in).
        assertEquals("✅ Ready – MT5 alerts will ring", Health.evaluate(facts(connection = Connection.WIFI, pcState = "sleep")).title)
        assertEquals("✅ Ready – MT5 alerts will ring", Health.evaluate(facts(connection = Connection.WIFI, pcAgoMs = null)).title)
        val notAllowed = Health.evaluate(
            facts().let {
                Health.Facts(
                    it.connection, it.alarmsEnabled, it.quietUntil, it.alarmVolume, it.alarmVolumeMax,
                    it.dndBlocksAlarms, it.popupAllowed, it.batteryUnrestricted, it.pcLastSeen, it.pcState,
                    it.openTerminals, it.mutedTerminals, it.now, it.stamp, wifiAllowed = false,
                )
            }
        )
        assertEquals("✅ Ready – 1 warning", notAllowed.title)
        assertEquals(listOf("Phone setup guide → Allow devices on your Wi-Fi."), notAllowed.hints)
    }

    private fun withPush(ready: Boolean) = facts(connection = Connection.WIFI).let {
        Health.Facts(
            it.connection, it.alarmsEnabled, it.quietUntil, it.alarmVolume, it.alarmVolumeMax,
            it.dndBlocksAlarms, it.popupAllowed, it.batteryUnrestricted, it.pcLastSeen, it.pcState,
            it.openTerminals, it.mutedTerminals, it.now, it.stamp, pushReady = ready,
        )
    }

    @Test
    fun firebaseReadyIsNotAWarning() {
        // Seen on the POCO: every line green, title "Ready – 1 warning" (the green Firebase line was counted).
        val ready = Health.evaluate(withPush(true))
        assertEquals("✅ Ready – MT5 alerts will ring", ready.title)
        assertEquals(Level.OK, ready.level)
        assertTrue(ready.checks.any { it.text == "Backup through Google (Firebase) ready" })
        assertTrue(ready.hints.isEmpty())
        assertEquals("✅ Ready – 1 warning", Health.evaluate(withPush(false)).title)
    }
}
