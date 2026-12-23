package com.gahmed.mt5pcalarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionMonitorTest {

    @Test
    fun disabledAlwaysResetsAndNeverRings() {
        val prev = MonitorState(armed = true, downSince = 1_000L, alerted = true)
        val res = ConnectionMonitorRules.step(
            enabled = false,
            isUp = false,
            isDown = true,
            now = 100_000L,
            delayMs = 30_000L,
            requireSeenUpFirst = false,
            current = prev,
        )
        assertFalse(res.shouldRing)
        assertEquals(MonitorState(), res.state)
    }

    @Test
    fun wifiDropWaitsToArmWhenRequired() {
        val initial = ConnectionMonitorRules.step(
            enabled = true,
            isUp = false,
            isDown = true,
            now = 10_000L,
            delayMs = 30_000L,
            requireSeenUpFirst = true,
            current = MonitorState(),
        )
        assertFalse(initial.shouldRing)
        assertFalse(initial.state.armed)

        val linked = ConnectionMonitorRules.step(
            enabled = true,
            isUp = true,
            isDown = false,
            now = 20_000L,
            delayMs = 30_000L,
            requireSeenUpFirst = true,
            current = initial.state,
        )
        assertFalse(linked.shouldRing)
        assertTrue(linked.state.armed)

        val dropStart = ConnectionMonitorRules.step(
            enabled = true,
            isUp = false,
            isDown = true,
            now = 30_000L,
            delayMs = 30_000L,
            requireSeenUpFirst = true,
            current = linked.state,
        )
        assertFalse(dropStart.shouldRing)
        assertEquals(30_000L, dropStart.state.downSince)

        val stillWaiting = ConnectionMonitorRules.step(
            enabled = true,
            isUp = false,
            isDown = true,
            now = 59_999L,
            delayMs = 30_000L,
            requireSeenUpFirst = true,
            current = dropStart.state,
        )
        assertFalse(stillWaiting.shouldRing)

        val ring = ConnectionMonitorRules.step(
            enabled = true,
            isUp = false,
            isDown = true,
            now = 60_000L,
            delayMs = 30_000L,
            requireSeenUpFirst = true,
            current = stillWaiting.state,
        )
        assertTrue(ring.shouldRing)
        assertTrue(ring.state.alerted)

        // Rings only once per drop.
        val repeat = ConnectionMonitorRules.step(
            enabled = true,
            isUp = false,
            isDown = true,
            now = 90_000L,
            delayMs = 30_000L,
            requireSeenUpFirst = true,
            current = ring.state,
        )
        assertFalse(repeat.shouldRing)

        // Re-arms once back up.
        val recovered = ConnectionMonitorRules.step(
            enabled = true,
            isUp = true,
            isDown = false,
            now = 100_000L,
            delayMs = 30_000L,
            requireSeenUpFirst = true,
            current = repeat.state,
        )
        assertFalse(recovered.shouldRing)
        assertFalse(recovered.state.alerted)
        assertEquals(0L, recovered.state.downSince)
    }

    @Test
    fun hotspotRingsImmediatelyIfAlreadyConfirmedOff() {
        val start = ConnectionMonitorRules.step(
            enabled = true,
            isUp = false,
            isDown = true,
            now = 1_000L,
            delayMs = 60_000L,
            requireSeenUpFirst = false,
            current = MonitorState(),
        )
        assertFalse(start.shouldRing)
        assertEquals(1_000L, start.state.downSince)

        val ring = ConnectionMonitorRules.step(
            enabled = true,
            isUp = false,
            isDown = true,
            now = 61_000L,
            delayMs = 60_000L,
            requireSeenUpFirst = false,
            current = start.state,
        )
        assertTrue(ring.shouldRing)
    }

    @Test
    fun unknownStateNeverRings() {
        val prev = MonitorState(armed = true, downSince = 1_000L, alerted = false)
        val res = ConnectionMonitorRules.step(
            enabled = true,
            isUp = false,
            isDown = false,
            now = 999_000L,
            delayMs = 30_000L,
            requireSeenUpFirst = false,
            current = prev,
        )
        assertFalse(res.shouldRing)
        assertEquals(prev, res.state)
    }

    @Test
    fun backwardsClockClampsDownSince() {
        val prev = MonitorState(armed = true, downSince = 500_000L, alerted = false)
        val res = ConnectionMonitorRules.step(
            enabled = true,
            isUp = false,
            isDown = true,
            now = 100_000L,
            delayMs = 30_000L,
            requireSeenUpFirst = false,
            current = prev,
        )
        assertFalse(res.shouldRing)
        assertEquals(100_000L, res.state.downSince)
    }

    @Test
    fun apInterfaceNames() {
        assertTrue(ConnectionMonitorRules.isApInterfaceName("ap0"))
        assertTrue(ConnectionMonitorRules.isApInterfaceName("ap_br_wlan0"))
        assertTrue(ConnectionMonitorRules.isApInterfaceName("swlan0"))
        assertTrue(ConnectionMonitorRules.isApInterfaceName("softap0"))
        assertTrue(ConnectionMonitorRules.isApInterfaceName("wlan1"))
        assertTrue(ConnectionMonitorRules.isApInterfaceName("wlan2"))
        assertFalse(ConnectionMonitorRules.isApInterfaceName("wlan0"))
        assertFalse(ConnectionMonitorRules.isApInterfaceName("rmnet_data0"))
        assertFalse(ConnectionMonitorRules.isApInterfaceName("lo"))
        assertFalse(ConnectionMonitorRules.isApInterfaceName("app0"))
    }

    @Test
    fun wifiApStateMapping() {
        assertEquals(HotspotState.ON, ConnectionMonitorRules.stateFromWifiApInt(13))
        assertEquals(HotspotState.OFF, ConnectionMonitorRules.stateFromWifiApInt(11))
        assertEquals(HotspotState.OFF, ConnectionMonitorRules.stateFromWifiApInt(14))
        assertEquals(HotspotState.UNKNOWN, ConnectionMonitorRules.stateFromWifiApInt(10))
        assertEquals(HotspotState.UNKNOWN, ConnectionMonitorRules.stateFromWifiApInt(12))
        assertEquals(HotspotState.UNKNOWN, ConnectionMonitorRules.stateFromWifiApInt(-1))
    }
}
