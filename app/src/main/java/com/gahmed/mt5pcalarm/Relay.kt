package com.gahmed.mt5pcalarm

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** The private link to the PC: built into the app from the same values as the PC's link.txt. */
object Link {
    val RELAY: String = BuildConfig.LINK_RELAY
    val topic: String = BuildConfig.LINK_TOPIC
    val crypto: LinkCrypto? = LinkCrypto.parseSecret(BuildConfig.LINK_KEY)?.let { LinkCrypto(it) }
    val isConfigured: Boolean = topic.isNotBlank() && crypto != null
}

/**
 * Keeps one long-lived connection to the relay (ntfy.sh) open, on a background thread, while
 * [LinkService] runs. The relay passes on whatever the PC bridge sends to our private topic; it
 * also sends a "keepalive" every 45 seconds, so silence for two minutes means the connection is
 * dead and gets replaced. After any reconnect it first fetches what was sent meanwhile (the relay
 * keeps messages for 12 hours), so nothing is lost while the phone was offline.
 */
object Relay {

    enum class State { OFF, CONNECTING, CONNECTED, WAITING }

    @Volatile
    var state = State.OFF
        private set

    /** When the relay last sent anything, keepalives included (epoch ms). */
    @Volatile
    var lastContact = 0L
        private set

    /** Why the last connection attempt failed, for the status line. */
    @Volatile
    var lastError: String? = null
        private set

    private const val READ_TIMEOUT_MS = 120_000
    private const val CONNECT_TIMEOUT_MS = 20_000
    private val RETRY_SECONDS = longArrayOf(2, 5, 10, 30, 60)

    private val main = Handler(Looper.getMainLooper())
    /** Released to cut a wait between connection attempts short. */
    private val wakeUp = Semaphore(0)
    private var thread: Thread? = null

    @Volatile
    private var running = false

    @Volatile
    private var connection: HttpURLConnection? = null

    @Volatile
    private var connectedNetwork: Network? = null
    private var networkCallbackRegistered = false

    fun start(context: Context) {
        val app = context.applicationContext
        if (!Link.isConfigured) return
        registerNetworkCallback(app)
        synchronized(this) {
            // A thread that was told to stop but hasn't finished yet carries on instead.
            running = true
            if (thread?.isAlive == true) return
            thread = Thread({ loop(app) }, "relay").apply {
                isDaemon = true
                start()
            }
        }
    }

    fun stop() {
        running = false
        connection?.disconnect()
        wakeUp.release()
    }

    /** Drops the current connection (if any) and connects again straight away. */
    fun reconnectNow() {
        connection?.disconnect()
        wakeUp.release()
    }

    /** Called by the watchdog: replaces a connection that has gone silent. */
    fun checkHealth(context: Context) {
        if (state == State.CONNECTED && System.currentTimeMillis() - lastContact > READ_TIMEOUT_MS + 30_000) {
            reconnectNow()
        }
        if (thread?.isAlive != true) start(context)
    }

    fun hasInternet(context: Context): Boolean = try {
        context.systemService<ConnectivityManager>().activeNetwork != null
    } catch (e: Exception) {
        true
    }

    private fun loop(context: Context) {
        val prefs = Prefs(context)
        val seen = AlertRules.SeenIds(prefs.seenIds)
        var failures = 0
        while (running) {
            setState(State.CONNECTING)
            wakeUp.drainPermits() // wake-ups from before this attempt are used up by it
            var conn: HttpURLConnection? = null
            try {
                if (prefs.linkedSince == 0L) prefs.linkedSince = System.currentTimeMillis()
                conn = (URL(streamUrl(prefs)).openConnection() as HttpURLConnection).apply {
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    setRequestProperty("User-Agent", "MT5PcAlarm/" + BuildConfig.VERSION_NAME)
                }
                connection = conn
                connectedNetwork = try {
                    context.systemService<ConnectivityManager>().activeNetwork
                } catch (e: Exception) {
                    null
                }
                if (conn.responseCode != 200) throw IllegalStateException("relay answered ${conn.responseCode}")
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    while (running) {
                        val line = reader.readLine() ?: break
                        handleLine(context, prefs, seen, line)
                        failures = 0
                    }
                }
                lastError = null
            } catch (e: Exception) {
                if (running) lastError = e.javaClass.simpleName
            } finally {
                connection = null
                conn?.disconnect()
            }
            if (!running) break
            setState(State.WAITING)
            val delay = RETRY_SECONDS[failures.coerceAtMost(RETRY_SECONDS.size - 1)]
            failures++
            try {
                wakeUp.tryAcquire(delay, TimeUnit.SECONDS)
            } catch (e: InterruptedException) {
                // Go again.
            }
        }
        setState(State.OFF)
    }

    /** Everything since the last message we got (the relay keeps 12 hours), or the last 35 minutes the first time. */
    private fun streamUrl(prefs: Prefs): String {
        val base = Link.RELAY + Link.topic + "/json"
        val last = prefs.lastMessageTime
        val oldest = System.currentTimeMillis() / 1000 - 12 * 3600
        return if (last > 0) "$base?since=${maxOf(last, oldest)}" else "$base?since=35m"
    }

    private fun handleLine(context: Context, prefs: Prefs, seen: AlertRules.SeenIds, raw: String) {
        val line = RelayLine.parse(raw) ?: return
        lastContact = System.currentTimeMillis()
        when (line.event) {
            "open" -> setState(State.CONNECTED)
            "message" -> {
                if (state != State.CONNECTED) setState(State.CONNECTED)
                if (!seen.add(line.id)) return
                prefs.seenIds = seen.serialize()
                if (line.time > prefs.lastMessageTime) prefs.lastMessageTime = line.time
                val json = Link.crypto?.open(line.message) ?: return // not from our PC: ignore
                val message = Payload.parse(json) ?: return
                // Keep the phone awake while the alarm starts.
                val wake = context.systemService<PowerManager>()
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mt5pcalarm:message")
                wake.acquire(10_000L)
                main.post { Inbox.handle(context, message, line.time * 1000) }
            }
        }
    }

    private fun setState(newState: State) {
        if (state == newState) return
        state = newState
        if (newState == State.CONNECTED) lastError = null
        Events.changed()
    }

    /** A new network (e.g. Wi-Fi ↔ mobile data): the old connection is dead, so connect again now. */
    private fun registerNetworkCallback(context: Context) {
        if (networkCallbackRegistered) return
        networkCallbackRegistered = true
        try {
            context.systemService<ConnectivityManager>().registerDefaultNetworkCallback(
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        when (state) {
                            State.WAITING -> reconnectNow()
                            State.CONNECTED -> if (network != connectedNetwork) reconnectNow()
                            else -> Unit
                        }
                    }

                    override fun onLost(network: Network) {
                        Events.changed()
                    }
                }
            )
        } catch (e: Exception) {
            networkCallbackRegistered = false
        }
    }
}
