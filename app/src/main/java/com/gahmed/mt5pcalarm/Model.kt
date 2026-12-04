package com.gahmed.mt5pcalarm

import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** One MT5 alert from the PC: what an indicator or EA showed with Alert(...). */
class PcAlert(
    /** When the PC saw it (epoch ms). */
    val time: Long,
    /** Which MT5 it came from, e.g. "Fusion Markets". */
    val terminal: String,
    /** The program and chart, e.g. "SmaEngulfScanner (CADJPY,H1)". Empty for instant alerts (MT5's Alert window doesn't show it). */
    val source: String,
    val text: String,
    val test: Boolean = false,
    /** Instant alert: how many more alerts fired at the same moment. Their text follows from the log. */
    val more: Int = 0,
    /** The text of one of those "more" alerts: list it, but the alarm already rang for it. */
    val silent: Boolean = false,
) {
    /** "SmaEngulfScanner" */
    val program: String
        get() = source.substringBefore(" (").trim()

    /** "CADJPY,H1", or empty. */
    val chart: String
        get() = source.substringAfter(" (", "").removeSuffix(")").trim()

    companion object {
        fun phoneTest(time: Long = System.currentTimeMillis()) = PcAlert(
            time, "This phone", "Test alarm", "This is how an MT5 alert from your PC will ring.", test = true,
        )
    }
}

class TerminalState(val name: String, val open: Boolean)

/**
 * What the PC bridge sends (inside the encryption). [mid] is the same on every copy of one message (the PC
 * sends each message every way it can), so the phone acts on it once. Older PC apps don't send one.
 */
sealed class PcMessage(val sent: Long, val mid: String?) {
    class Alerts(sent: Long, val alerts: List<PcAlert>, mid: String? = null) : PcMessage(sent, mid)

    /**
     * Sent when the PC bridge starts, every 15 minutes, when an MT5 opens or closes, and when the PC goes
     * away. [state] is "on", or "sleep", "shutdown" or "logoff" for the goodbye.
     */
    class Heartbeat(
        sent: Long,
        val bridge: String,
        val started: Boolean,
        val state: String,
        val terminals: List<TerminalState>,
        mid: String? = null,
    ) : PcMessage(sent, mid)
}

object Payload {

    fun parse(json: String): PcMessage? = try {
        val o = JSONObject(json)
        val sent = o.optLong("sent")
        val mid = o.optString("mid").takeIf { it.isNotBlank() }
        when (o.optString("type")) {
            "alerts" -> {
                val array = o.optJSONArray("alerts")
                val alerts = (0 until (array?.length() ?: 0)).mapNotNull { i ->
                    val a = array!!.optJSONObject(i) ?: return@mapNotNull null
                    PcAlert(
                        time = a.optLong("time", sent),
                        terminal = a.optString("terminal"),
                        source = a.optString("source"),
                        text = a.optString("text"),
                        test = a.optBoolean("test", false),
                        more = a.optInt("more", 0).coerceAtLeast(0),
                        silent = a.optBoolean("silent", false),
                    )
                }
                if (alerts.isEmpty()) null else PcMessage.Alerts(sent, alerts, mid)
            }
            "heartbeat" -> {
                val array = o.optJSONArray("terminals")
                val terminals = (0 until (array?.length() ?: 0)).mapNotNull { i ->
                    val t = array!!.optJSONObject(i) ?: return@mapNotNull null
                    TerminalState(t.optString("name"), t.optBoolean("open", false))
                }
                PcMessage.Heartbeat(
                    sent, o.optString("bridge"), o.optBoolean("started", false), o.optString("state", "on"), terminals,
                    mid,
                )
            }
            else -> null
        }
    } catch (e: Exception) {
        null
    }
}

/** One line of the relay's JSON stream: {"id":…,"time":…,"event":"message","message":…}. */
class RelayLine(val event: String, val id: String, val time: Long, val message: String) {
    companion object {
        fun parse(line: String): RelayLine? = try {
            val o = JSONObject(line)
            RelayLine(o.optString("event"), o.optString("id"), o.optLong("time"), o.optString("message"))
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * Opens what the PC bridge sends: "m1." + base64(iv | AES-256-CBC ciphertext | HMAC-SHA256 of both).
 * Both keys come from the shared 32-byte secret, so nobody on the way can read or fake an alert.
 * Must match Seal() in pc/Bridge.cs. The Wi-Fi link proves both ends know the secret with [proof]
 * (see tests/direct_reference.py).
 */
class LinkCrypto(secret: ByteArray) {

    private val encKey: ByteArray
    private val macKey: ByteArray
    private val authKey: ByteArray

    /** The Firebase topic the phone listens on: secret, so nobody else can send to it or listen in. */
    val pushTopic: String

    init {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        encKey = mac.doFinal("mt5pcalarm-enc".toByteArray(Charsets.US_ASCII))
        macKey = mac.doFinal("mt5pcalarm-mac".toByteArray(Charsets.US_ASCII))
        authKey = mac.doFinal("mt5pcalarm-auth".toByteArray(Charsets.US_ASCII))
        pushTopic = "mt5pca-" + mac.doFinal("mt5pcalarm-push".toByteArray(Charsets.US_ASCII))
            .copyOf(16).joinToString("") { "%02x".format(it) }
    }

    /** HMAC-SHA256(authKey, label + parts): shows the other end knows the secret, without revealing it. */
    fun proof(label: String, vararg parts: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(authKey, "HmacSHA256"))
        mac.update(label.toByteArray(Charsets.US_ASCII))
        parts.forEach { mac.update(it) }
        return mac.doFinal()
    }

    /** Seals [text] the same way the PC does, for the phone's answers on the Wi-Fi link. */
    fun seal(text: String): String {
        val iv = ByteArray(IV).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(encKey, "AES"), IvParameterSpec(iv))
        val body = iv + cipher.doFinal(text.toByteArray(Charsets.UTF_8))
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(macKey, "HmacSHA256"))
        return PREFIX + Base64.getEncoder().encodeToString(body + mac.doFinal(body))
    }

    /** The JSON inside, or null if the message isn't from the PC or was changed on the way. */
    fun open(message: String): String? {
        if (!message.startsWith(PREFIX)) return null
        val bytes = try {
            Base64.getDecoder().decode(message.substring(PREFIX.length).trim())
        } catch (e: IllegalArgumentException) {
            return null
        }
        if (bytes.size < IV + BLOCK + TAG) return null
        val macStart = bytes.size - TAG
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(macKey, "HmacSHA256"))
        mac.update(bytes, 0, macStart)
        if (!MessageDigest.isEqual(mac.doFinal(), bytes.copyOfRange(macStart, bytes.size))) return null
        return try {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(encKey, "AES"), IvParameterSpec(bytes, 0, IV))
            String(cipher.doFinal(bytes, IV, macStart - IV), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }

    companion object {
        const val PREFIX = "m1."
        private const val IV = 16
        private const val BLOCK = 16
        private const val TAG = 32

        /** The secret as stored in link.txt and the LINK_KEY build secret, or null if it isn't valid. */
        fun parseSecret(base64: String): ByteArray? = try {
            Base64.getDecoder().decode(base64.trim()).takeIf { it.size == 32 }
        } catch (e: IllegalArgumentException) {
            null
        }
    }
}
