package com.gahmed.mt5pcalarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalTime

class AlertRulesTest {

    private val now = 1_800_000_000_000L
    private val linkedSince = now - 3_600_000L

    private fun alert(ageMs: Long, test: Boolean = false) =
        PcAlert(now - ageMs, "Fusion Markets", "Scanner (EURUSD,M5)", "signal", test)

    private fun outcome(
        alert: PcAlert,
        alarms: Boolean = true,
        quiet: Boolean = false,
        muted: Boolean = false,
        since: Long = linkedSince,
        onSince: Long = now, // by default: the phone was off when the alert fired
    ) = AlertRules.outcome(alert, now, since, alarms, quiet, muted, onSince)

    @Test
    fun freshAlertRings() {
        assertEquals(Outcome.RANG, outcome(alert(3_000)))
        assertEquals(Outcome.RANG, outcome(alert(-5_000))) // PC clock a little ahead
    }

    @Test
    fun alertFromWhileThePhoneWasOffRingsUpTo15Minutes() {
        assertEquals(Outcome.LATE, outcome(alert(5 * 60_000L)))
        assertEquals(Outcome.LATE, outcome(alert(15 * 60_000L)))
        assertEquals(Outcome.TOO_OLD, outcome(alert(15 * 60_000L + 1)))
    }

    @Test
    fun alertFromWhileThePhoneWasOnRingsHoweverLate() {
        val longAgo = now - 48 * 3_600_000L
        val hour = 3_600_000L
        assertEquals(Outcome.LATE, outcome(alert(20 * 60_000L), onSince = longAgo, since = longAgo))
        assertEquals(Outcome.LATE, outcome(alert(11 * hour), onSince = longAgo, since = longAgo))
        assertEquals(Outcome.TOO_OLD, outcome(alert(12 * hour + 1), onSince = longAgo, since = longAgo))
        assertEquals(Outcome.TOO_OLD, outcome(alert(2 * hour), onSince = longAgo)) // before the app connected
        assertEquals(Outcome.QUIET, outcome(alert(20 * 60_000L), onSince = longAgo, quiet = true))
    }

    @Test
    fun alertsFromBeforeTheAppConnectedDontRing() {
        assertEquals(Outcome.TOO_OLD, outcome(alert(5 * 60_000L), since = now - 60_000L))
        assertEquals(Outcome.RANG, outcome(alert(30_000L), since = now - 60_000L))
    }

    @Test
    fun switchesQuietHoursAndMutedTerminals() {
        assertEquals(Outcome.OFF, outcome(alert(1_000), alarms = false))
        assertEquals(Outcome.MUTED, outcome(alert(1_000), muted = true))
        assertEquals(Outcome.QUIET, outcome(alert(1_000), quiet = true))
        assertFalse(Outcome.QUIET.rings)
    }

    @Test
    fun followUpDetailsNeverRingAgain() {
        val followUp = PcAlert(now - 30_000L, "Fusion Markets", "Scanner (EURUSD,M5)", "signal", silent = true)
        assertEquals(Outcome.WITH_OTHERS, outcome(followUp))
        assertFalse(Outcome.WITH_OTHERS.rings)
        val stale = PcAlert(now - 20 * 60_000L, "Fusion Markets", "", "signal", silent = true)
        assertEquals(Outcome.TOO_OLD, outcome(stale))
    }

    @Test
    fun pcTestRingsEvenInQuietHoursOrWhenSwitchedOff() {
        assertEquals(Outcome.RANG, outcome(alert(1_000, test = true), alarms = false, quiet = true, muted = true))
        assertEquals(Outcome.TOO_OLD, outcome(alert(20 * 60_000L, test = true)))
    }

    @Test
    fun quietHoursOverMidnight() {
        assertTrue(AlertRules.inQuietHours(22 * 60, 7 * 60, LocalTime.of(23, 30)))
        assertTrue(AlertRules.inQuietHours(22 * 60, 7 * 60, LocalTime.of(6, 59)))
        assertFalse(AlertRules.inQuietHours(22 * 60, 7 * 60, LocalTime.of(7, 0)))
        assertFalse(AlertRules.inQuietHours(22 * 60, 7 * 60, LocalTime.of(12, 0)))
        assertTrue(AlertRules.inQuietHours(13 * 60, 14 * 60, LocalTime.of(13, 15)))
        assertFalse(AlertRules.inQuietHours(9 * 60, 9 * 60, LocalTime.of(9, 0)))
    }

    @Test
    fun seenIdsRingOnceAndSurviveARestart() {
        val seen = AlertRules.SeenIds("", max = 3)
        assertTrue(seen.add("a"))
        assertFalse(seen.add("a"))
        assertTrue(seen.add("b"))
        val restored = AlertRules.SeenIds(seen.serialize(), max = 3)
        assertFalse(restored.add("b"))
        assertTrue(restored.add("c"))
        assertTrue(restored.add("d")) // pushes out "a"
        assertTrue(restored.add("a"))
        assertFalse(restored.add(""))
    }
}
