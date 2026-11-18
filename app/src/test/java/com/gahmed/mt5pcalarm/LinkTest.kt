package com.gahmed.mt5pcalarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkTest {

    // Written by the PC bridge itself (MT5PcAlarmBridge.exe --vector) with the fixed test secret
    // 00 01 02 … 1F, so this proves the phone opens exactly what the PC seals.
    private val secret = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="
    private val plain = "{\"v\":1,\"type\":\"alerts\",\"sent\":1795000000000,\"alerts\":[{\"time\":1795000000000," +
        "\"terminal\":\"Fusion Markets\",\"source\":\"SmaEngulfScanner (CADJPY,H1)\"," +
        "\"text\":\"SMA engulf: M5 CADJPY SELL | stoch 96 ✓\"}]}"
    private val sealed = "m1.QL9Y2y+3I1ylH/ppvw6Z6BNTru0pcw8u2WfNPykLNvcgTO7KxGvuW6iDSlwx4F71Fhhzy0/IQsxPIGn0p1QZQgVpneEG" +
        "M87qFD4h5PpcW3q40YQzFCy/DnVznhuhSd/ibkPudD69P7W1CdOLwFh/vaJwRETbvpZLDPIderDtb6BN9c8d0aBAdMr3G7gdyTkGKLMO" +
        "+LBd06Wi6ikOnnZJ99pT5DZB4hpwXpwnZAzclQxov9WzmkEiiQ70T9TJVv7XXjgW1a/ZV8Vj9f/XfbyebOaz/hmeX8Fl2zdORI1rbchb" +
        "5lgJ/ArnCH8VJap98c0WJWlaGX2fXB5OsxvXl8Z+Ag=="

    private val crypto = LinkCrypto(LinkCrypto.parseSecret(secret)!!)

    @Test
    fun opensWhatThePcSealed() {
        assertEquals(plain, crypto.open(sealed))
    }

    @Test
    fun rejectsChangedMessages() {
        val tampered = sealed.substring(0, 40) + (if (sealed[40] == 'A') 'B' else 'A') + sealed.substring(41)
        assertNull(crypto.open(tampered))
        assertNull(crypto.open("hello"))
        assertNull(crypto.open("m1.not base64!"))
        assertNull(crypto.open("m1.AAAA"))
    }

    @Test
    fun rejectsAnotherKey() {
        val other = LinkCrypto(ByteArray(32) { 7 })
        assertNull(other.open(sealed))
    }

    @Test
    fun secretMustBe32Bytes() {
        assertNotNull(LinkCrypto.parseSecret(secret))
        assertNull(LinkCrypto.parseSecret(""))
        assertNull(LinkCrypto.parseSecret("AAEC"))
        assertNull(LinkCrypto.parseSecret("not base64!"))
    }

    @Test
    fun parsesAlerts() {
        val message = Payload.parse(plain) as PcMessage.Alerts
        assertEquals(1795000000000L, message.sent)
        val alert = message.alerts.single()
        assertEquals("Fusion Markets", alert.terminal)
        assertEquals("SmaEngulfScanner", alert.program)
        assertEquals("CADJPY,H1", alert.chart)
        assertEquals("SMA engulf: M5 CADJPY SELL | stoch 96 ✓", alert.text)
        assertFalse(alert.test)
        assertEquals(0, alert.more)
        assertFalse(alert.silent)
    }

    @Test
    fun parsesInstantAndFollowUpAlerts() {
        // As bridge 1.2 sends them: instant from MT5's Alert window (no source, "+1 more"), then the
        // other alert's text from the log, silent.
        val json = "{\"v\":1,\"type\":\"alerts\",\"sent\":9,\"alerts\":[" +
            "{\"time\":8,\"terminal\":\"Ultima Markets\",\"source\":\"\",\"text\":\"alert 3\",\"more\":1}," +
            "{\"time\":8,\"terminal\":\"Ultima Markets\",\"source\":\"MT5PcAlarmTest (EURUSD,H1)\",\"text\":\"alert 2\",\"silent\":true}]}"
        val (instant, followUp) = (Payload.parse(json) as PcMessage.Alerts).alerts
        assertEquals(1, instant.more)
        assertFalse(instant.silent)
        assertEquals("", instant.program)
        assertEquals("", instant.chart)
        assertTrue(followUp.silent)
        assertEquals("MT5PcAlarmTest", followUp.program)
    }

    @Test
    fun parsesHeartbeat() {
        val json = "{\"v\":1,\"type\":\"heartbeat\",\"sent\":5,\"bridge\":\"1.0\",\"started\":true," +
            "\"terminals\":[{\"name\":\"FTMO Global Markets\",\"open\":false},{\"name\":\"Fusion Markets\",\"open\":true}]}"
        val message = Payload.parse(json) as PcMessage.Heartbeat
        assertTrue(message.started)
        assertEquals("on", message.state) // bridge 1.0 didn't send a state
        assertEquals(listOf("FTMO Global Markets", "Fusion Markets"), message.terminals.map { it.name })
        assertEquals(listOf(false, true), message.terminals.map { it.open })

        val goodbye = Payload.parse(
            "{\"v\":1,\"type\":\"heartbeat\",\"sent\":6,\"bridge\":\"1.1\",\"started\":false,\"state\":\"sleep\",\"terminals\":[]}"
        ) as PcMessage.Heartbeat
        assertEquals("sleep", goodbye.state)
    }

    @Test
    fun ignoresUnknownOrBrokenPayloads() {
        assertNull(Payload.parse("{\"v\":1,\"type\":\"something else\"}"))
        assertNull(Payload.parse("{\"v\":1,\"type\":\"alerts\",\"alerts\":[]}"))
        assertNull(Payload.parse("not json"))
    }

    @Test
    fun parsesRelayLines() {
        val line = RelayLine.parse(
            "{\"id\":\"dO954P1w7RXy\",\"time\":1794995653,\"expires\":1795038853,\"event\":\"message\"," +
                "\"topic\":\"x\",\"message\":\"m1.abc\"}"
        )!!
        assertEquals("message", line.event)
        assertEquals("dO954P1w7RXy", line.id)
        assertEquals(1794995653L, line.time)
        assertEquals("m1.abc", line.message)
        assertEquals("keepalive", RelayLine.parse("{\"id\":\"a\",\"time\":1,\"event\":\"keepalive\",\"topic\":\"x\"}")!!.event)
        assertNull(RelayLine.parse("garbage"))
    }
}
