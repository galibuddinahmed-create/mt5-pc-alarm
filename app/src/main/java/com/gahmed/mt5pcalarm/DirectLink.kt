package com.gahmed.mt5pcalarm

import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * The Wi-Fi link: the main way alerts arrive when the phone is on the same Wi-Fi as the PC. The phone
 * listens; the PC finds it with a broadcast search and connects out, so the PC needs no firewall change.
 * Over the Wi-Fi an alert takes a fraction of a second and needs no internet. The phone confirms each
 * message ("ack" with its mid); the PC sends it through Firebase only if that doesn't come within 2
 * seconds. The protocol is written out in tests/direct_reference.py.
 */
object DirectLink {

    const val PORT = 47823
    private val PROBE = "MT5PCA?1".toByteArray()
    private val REPLY = "MT5PCA!1".toByteArray()

    /** The PC pings every 20 seconds. */
    private const val SILENT_MS = 50_000
    private const val HANDSHAKE_MS = 3_000
    private const val MAX_PENDING = 2

    private val random = SecureRandom()
    private val pending = AtomicInteger()

    @Volatile
    private var server: ServerSocket? = null

    @Volatile
    private var udp: DatagramSocket? = null

    @Volatile
    private var current: Socket? = null

    /** Where frames to the linked PC go. */
    @Volatile
    private var out: DataOutputStream? = null

    @Volatile
    private var lastFrame = 0L

    @Volatile
    var peer: String? = null
        private set

    private var multicastLock: WifiManager.MulticastLock? = null

    fun isLinked(): Boolean = current != null && SystemClock.elapsedRealtime() - lastFrame <= SILENT_MS

    /** Android 17+ asks the user before an app may talk to devices on the Wi-Fi. */
    fun localNetworkAllowed(context: Context): Boolean =
        Build.VERSION.SDK_INT < 37 ||
            context.checkSelfPermission(LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

    const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

    /** Starts listening, or restarts whatever died. Safe to call often. */
    @Synchronized
    fun ensure(context: Context) {
        val crypto = Link.crypto ?: return
        val app = context.applicationContext
        if (server?.isClosed != false) {
            server = try {
                ServerSocket().apply {
                    reuseAddress = true
                    try {
                        bind(InetSocketAddress(PORT))
                    } catch (e: Exception) {
                        bind(InetSocketAddress(0)) // the port is taken: any port; the search answer says which
                    }
                }
            } catch (e: Exception) {
                Diary.add(app, "Couldn't listen on the Wi-Fi: ${e.javaClass.simpleName}")
                null
            }
            server?.let { s -> thread(isDaemon = true, name = "wifi-accept") { acceptLoop(app, crypto, s) } }
        }
        if (udp?.isClosed != false) {
            udp = try {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(PORT))
                }
            } catch (e: Exception) {
                null
            }
            udp?.let { u -> thread(isDaemon = true, name = "wifi-search") { searchLoop(app, crypto, u) } }
        }
        // Wi-Fi chips drop broadcasts to save battery; while there's no link, the PC's search must get through.
        updateMulticastLock(app, wanted = !isLinked())
    }

    @Synchronized
    fun stop(context: Context) {
        try {
            server?.close()
        } catch (e: Exception) {
        }
        try {
            udp?.close()
        } catch (e: Exception) {
        }
        drop(current)
        server = null
        udp = null
        updateMulticastLock(context.applicationContext, wanted = false)
    }

    private fun acceptLoop(app: Context, crypto: LinkCrypto, s: ServerSocket) {
        while (!s.isClosed) {
            val socket = try {
                s.accept()
            } catch (e: Exception) {
                break
            }
            if (pending.incrementAndGet() > MAX_PENDING) {
                pending.decrementAndGet()
                socket.closeQuietly()
                continue
            }
            thread(isDaemon = true, name = "wifi-link") { serve(app, crypto, socket) }
        }
    }

    private fun serve(app: Context, crypto: LinkCrypto, socket: Socket) {
        var counted = true
        try {
            socket.soTimeout = HANDSHAKE_MS
            socket.tcpNoDelay = true
            val input = DataInputStream(socket.getInputStream())
            val output = DataOutputStream(socket.getOutputStream())
            val np = ByteArray(16).also { random.nextBytes(it) }
            output.write(np)
            output.flush()
            val got = ByteArray(48).also { input.readFully(it) }
            val nc = got.copyOfRange(0, 16)
            if (!MessageDigest.isEqual(got.copyOfRange(16, 48), crypto.proof("pc", np, nc))) {
                socket.closeQuietly()
                return
            }
            output.write(crypto.proof("phone", nc, np))
            output.flush()
            pending.decrementAndGet()
            counted = false

            socket.soTimeout = SILENT_MS
            val previous = current
            lastFrame = SystemClock.elapsedRealtime()
            peer = socket.inetAddress.hostAddress
            current = socket
            drop(previous)
            Diary.add(app, "Wi-Fi link to the PC is up ($peer)")
            updateMulticastLock(app, wanted = false)
            Events.changed()
            out = output
            // Tells the PC this phone's Firebase address, for the backup route.
            writeFrame(output, crypto.seal(hello()))

            while (current === socket) {
                val length = input.readInt()
                if (length !in 1..65_536) break
                val frame = ByteArray(length).also { input.readFully(it) }
                lastFrame = SystemClock.elapsedRealtime()
                val json = crypto.open(String(frame, Charsets.US_ASCII)) ?: continue
                val isPing = try {
                    JSONObject(json).optString("type") == "ping"
                } catch (e: Exception) {
                    continue
                }
                if (isPing) {
                    writeFrame(output, crypto.seal("""{"v":1,"type":"pong","t":${System.currentTimeMillis()}}"""))
                    continue
                }
                val message = Payload.parse(json)
                Delivery.deliver(app, message, System.currentTimeMillis(), "Wi-Fi")
                // Got it: the PC needn't send this one through Firebase too.
                message?.mid?.let { writeFrame(output, crypto.seal(ack(it))) }
            }
        } catch (e: Exception) {
            // Closed, timed out or garbled: the PC dials again.
        } finally {
            if (counted) pending.decrementAndGet()
            if (current === socket) {
                current = null
                peer = null
                out = null
                Diary.add(app, "Wi-Fi link to the PC is down")
                updateMulticastLock(app, wanted = true)
                Handler(Looper.getMainLooper()).post { ConnectionMonitor.check(app) }
                Events.changed()
            }
            socket.closeQuietly()
        }
    }

    private fun searchLoop(app: Context, crypto: LinkCrypto, u: DatagramSocket) {
        val buffer = ByteArray(128)
        while (!u.isClosed) {
            try {
                val packet = DatagramPacket(buffer, buffer.size)
                u.receive(packet)
                val data = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
                if (data.size != 56 || !data.copyOfRange(0, 8).contentEquals(PROBE)) continue
                val nonce = data.copyOfRange(8, 24)
                if (!MessageDigest.isEqual(data.copyOfRange(24, 56), crypto.proof("probe", nonce))) continue
                val port = ByteBuffer.allocate(2).putShort((server?.localPort ?: PORT).toShort()).array()
                val answer = REPLY + nonce + port + crypto.proof("reply", nonce, port)
                u.send(DatagramPacket(answer, answer.size, packet.socketAddress))
                if (!isLinked()) Diary.add(app, "Answered the PC's search on the Wi-Fi")
            } catch (e: Exception) {
                if (u.isClosed) break
            }
        }
    }

    /** Tells the linked PC this phone's Firebase address again (it changed). Any thread. */
    fun sayHello() {
        val o = out ?: return
        val crypto = Link.crypto ?: return
        thread(isDaemon = true, name = "wifi-hello") {
            try {
                writeFrame(o, crypto.seal(hello()))
            } catch (e: Exception) {
                // The link is going; the next one says hello again.
            }
        }
    }

    private fun ack(mid: String): String = JSONObject()
        .put("v", 1)
        .put("type", "ack")
        .put("mid", mid)
        .toString()

    private fun hello(): String = JSONObject()
        .put("v", 1)
        .put("type", "hello")
        .put("app", BuildConfig.VERSION_NAME)
        .put("push", Push.token.orEmpty())
        .toString()

    private fun writeFrame(o: DataOutputStream, sealed: String) {
        val bytes = sealed.toByteArray(Charsets.US_ASCII)
        synchronized(o) {
            o.writeInt(bytes.size)
            o.write(bytes)
            o.flush()
        }
    }

    private fun drop(socket: Socket?) {
        socket ?: return
        if (current === socket) current = null
        thread(isDaemon = true, name = "wifi-close") { socket.closeQuietly() }
    }

    @Synchronized
    private fun updateMulticastLock(app: Context, wanted: Boolean) {
        try {
            val lock = multicastLock ?: app.systemService<WifiManager>().createMulticastLock("mt5pcalarm:search")
                .apply { setReferenceCounted(false) }
                .also { multicastLock = it }
            if (wanted && !lock.isHeld) lock.acquire()
            if (!wanted && lock.isHeld) lock.release()
        } catch (e: Exception) {
            // Without it the search may not get through with the screen off; the backup route still works.
        }
    }

    private fun Socket.closeQuietly() {
        try {
            close()
        } catch (e: Exception) {
        }
    }

}
