package com.gahmed.mt5pcalarm

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The private link to the PC: built into the app from the same values as the PC's link.txt. */
object Link {
    val RELAY: String = BuildConfig.LINK_RELAY
    val topic: String = BuildConfig.LINK_TOPIC
    val crypto: LinkCrypto? = LinkCrypto.parseSecret(BuildConfig.LINK_KEY)?.let { LinkCrypto(it) }
    val isConfigured: Boolean = topic.isNotBlank() && crypto != null
}

/**
 * Gets what the PC sends to our private topic on the relay (ntfy.sh), two independent ways:
 *
 * - **The stream**: one long-lived connection that delivers within a second. The relay sends a keepalive
 *   every 45 seconds, so [SILENT_MS] without a line means it's dead, however open it looks. A dead or stuck
 *   attempt is abandoned (a new thread takes over); it is never waited for.
 * - **The backup poll** ([poll]): a short request every minute for anything sent since the last message.
 *   It's how an alert still arrives while the stream is broken by battery saving.
 *
 * All timing uses elapsedRealtime, which keeps counting while the phone sleeps; socket and Thread timeouts
 * don't, which is why [checkHealth] judges the connection itself. The relay keeps messages for 12 hours.
 */
object Relay {

    enum class State { OFF, CONNECTING, CONNECTED, WAITING }

    @Volatile
    var state = State.OFF
        private set

    /** Why the last connection attempt failed, for the diagnostic report. */
    @Volatile
    var lastError: String? = null
        private set

    /** The phone has internet, but Android or HyperOS keeps this app from using it. */
    @Volatile
    private var blockedByPhone = false

    /** No stream line for this long = dead (keepalives come every 45 seconds). */
    const val SILENT_MS = 75_000L

    private const val CONNECT_STUCK_MS = 30_000L
    private const val WAIT_STUCK_MS = 90_000L
    private const val READ_TIMEOUT_MS = 120_000
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val POLL_TIMEOUT_MS = 12_000
    private const val POLL_STUCK_MS = 30_000L

    /** A poll that worked this recently means alerts are getting through, if up to a minute late. */
    private const val POLL_FRESH_MS = 100_000L

    /** Asked for again on every request, so nothing falls between two requests; ids are de-duplicated. */
    private const val OVERLAP_SECONDS = 120L

    private val RETRY_SECONDS = longArrayOf(2, 3, 5, 10, 20, 30)

    private val main = Handler(Looper.getMainLooper())
    private val wakeUp = Semaphore(0)
    private val receiveLock = Any()
    private var seen: AlertRules.SeenIds? = null

    /** Each stream thread works for one generation and leaves as soon as that isn't current. */
    @Volatile
    private var generation = 0
    private var streamThread: Thread? = null

    @Volatile
    private var connection: HttpURLConnection? = null

    @Volatile
    private var stateSince = 0L

    @Volatile
    private var lastLine = 0L

    @Volatile
    private var lastPollOk = 0L

    @Volatile
    private var lastPollStart = 0L

    @Volatile
    private var pollRunning = false

    @Volatile
    private var failures = 0

    @Volatile
    private var connectedNetwork: Network? = null
    private var networkCallbackRegistered = false

    private fun now() = SystemClock.elapsedRealtime()

    fun streamIsFresh(): Boolean = state == State.CONNECTED && now() - lastLine <= SILENT_MS

    fun backupWorks(): Boolean = lastPollOk > 0 && now() - lastPollOk <= POLL_FRESH_MS

    fun start(context: Context) {
        if (!Link.isConfigured) return
        val app = context.applicationContext
        registerNetworkCallback(app)
        synchronized(this) {
            if (streamThread?.isAlive == true) return
            launchStream(app)
        }
    }

    fun stop() {
        synchronized(this) {
            generation++
            streamThread = null
            abandonConnection()
        }
        wakeUp.release()
        setState(State.OFF)
    }

    /** Abandons the current attempt, whatever it's stuck in, and connects afresh. */
    fun restart(context: Context, why: String) {
        if (!Link.isConfigured) return
        val app = context.applicationContext
        synchronized(this) {
            abandonConnection()
            launchStream(app)
        }
        wakeUp.release()
        Diary.add(app, "Reconnecting: $why")
    }

    /** Starts the stream if needed and replaces it if it's dead or stuck. */
    fun checkHealth(context: Context) {
        start(context)
        val inState = now() - stateSince
        when (state) {
            State.CONNECTED ->
                if (now() - lastLine > SILENT_MS) restart(context, "nothing heard for ${(now() - lastLine) / 1000} s")
            State.CONNECTING -> if (inState > CONNECT_STUCK_MS) restart(context, "connecting got stuck")
            State.WAITING -> if (inState > WAIT_STUCK_MS) restart(context, "retry timer was held up")
            State.OFF -> Unit
        }
    }

    /** Fetches anything sent since the last message, unless that was done less than [minGapMs] ago. */
    fun poll(context: Context, minGapMs: Long = 0L, done: (() -> Unit)? = null) {
        val app = context.applicationContext
        val started = now()
        val stillRunning = pollRunning && started - lastPollStart < POLL_STUCK_MS
        val tooSoon = lastPollStart > 0 && started - lastPollStart < minGapMs
        if (!Link.isConfigured || stillRunning || tooSoon) {
            done?.invoke()
            return
        }
        pollRunning = true
        lastPollStart = started
        val wake = wakeLock(app, "poll").apply { acquire(POLL_STUCK_MS) }
        thread(isDaemon = true, name = "relay-poll") {
            var conn: HttpURLConnection? = null
            try {
                conn = open(requestUrl(Prefs(app), poll = true), POLL_TIMEOUT_MS)
                if (conn.responseCode != 200) throw IllegalStateException("relay answered ${conn.responseCode}")
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    reader.forEachLine { receive(app, it) }
                }
                lastPollOk = now()
                blockedByPhone = false
            } catch (e: Exception) {
                lastError = describe(e)
            } finally {
                conn?.disconnect()
                // A newer poll may have taken over from this one if it got stuck.
                if (lastPollStart == started) pollRunning = false
                Events.changed()
                // The message handling posted above runs first, on its own wake lock.
                done?.let { finished -> main.post { finished() } }
                if (wake.isHeld) {
                    try {
                        wake.release()
                    } catch (e: RuntimeException) {
                        // Its time ran out just now.
                    }
                }
            }
        }
    }

    fun hasInternet(context: Context): Boolean = try {
        context.systemService<ConnectivityManager>().activeNetwork != null
    } catch (e: Exception) {
        true
    }

    /** True when there is internet and the phone is keeping it from this app (Android then reports none). */
    @Suppress("DEPRECATION")
    fun isBlocked(context: Context): Boolean = blockedByPhone || try {
        val cm = context.systemService<ConnectivityManager>()
        cm.activeNetwork == null && cm.allNetworks.any {
            cm.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        }
    } catch (e: Exception) {
        false
    }

    // --- The stream ---------------------------------------------------------------------

    /** Call while holding this object's lock. */
    private fun launchStream(app: Context) {
        val mine = ++generation
        wakeUp.drainPermits()
        setState(State.CONNECTING)
        stateSince = now()
        streamThread = thread(isDaemon = true, name = "relay-$mine") { streamLoop(app, mine) }
    }

    private fun abandonConnection() {
        val old = connection ?: return
        connection = null
        // Closing a socket can block, and isn't allowed on the main thread.
        thread(isDaemon = true, name = "relay-close") {
            try {
                old.disconnect()
            } catch (e: Exception) {
                // It's being thrown away anyway.
            }
        }
    }

    private fun streamLoop(app: Context, mine: Int) {
        fun current() = mine == generation
        val prefs = Prefs(app)
        while (current()) {
            setState(State.CONNECTING)
            var conn: HttpURLConnection? = null
            try {
                if (prefs.linkedSince == 0L) prefs.linkedSince = System.currentTimeMillis()
                conn = open(requestUrl(prefs, poll = false), READ_TIMEOUT_MS)
                if (!current()) break
                connection = conn
                connectedNetwork = app.systemService<ConnectivityManager>().activeNetwork
                if (conn.responseCode != 200) throw IllegalStateException("relay answered ${conn.responseCode}")
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    while (current()) {
                        val line = reader.readLine() ?: break
                        if (!current()) break
                        lastLine = now()
                        if (state != State.CONNECTED) {
                            blockedByPhone = false
                            lastError = null
                            setState(State.CONNECTED)
                            Diary.add(app, "Connected")
                        }
                        failures = 0
                        receive(app, line)
                    }
                }
            } catch (e: Exception) {
                if (current()) {
                    lastError = describe(e)
                    if (failures == 0) Diary.add(app, "Connection failed: ${describe(e)}")
                }
            } finally {
                if (connection === conn) connection = null
                conn?.disconnect()
            }
            if (!current()) break
            setState(State.WAITING)
            val delay = RETRY_SECONDS[failures.coerceAtMost(RETRY_SECONDS.size - 1)]
            failures++
            try {
                wakeUp.tryAcquire(delay, TimeUnit.SECONDS)
            } catch (e: InterruptedException) {
                // Go again.
            }
        }
    }

    private fun open(url: String, readTimeoutMs: Int): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = readTimeoutMs
            useCaches = false
            // Never reuse a pooled socket: after battery saving cuts it off, it looks fine and is dead.
            setRequestProperty("Connection", "close")
            setRequestProperty("User-Agent", "MT5PcAlarm/" + BuildConfig.VERSION_NAME)
        }

    private fun requestUrl(prefs: Prefs, poll: Boolean): String {
        val base = Link.RELAY + Link.topic + "/json?" + if (poll) "poll=1&" else ""
        val last = prefs.lastMessageTime
        // The very first time: the last 35 minutes, to pick up the PC's latest check-in.
        if (last <= 0) return base + "since=35m"
        val oldest = System.currentTimeMillis() / 1000 - 12 * 3600
        return base + "since=${maxOf(last - OVERLAP_SECONDS, oldest)}"
    }

    /** A line from either way in. Each message is acted on once, and only then remembered as done. */
    private fun receive(app: Context, raw: String) {
        val line = RelayLine.parse(raw) ?: return
        if (line.event != "message") return
        synchronized(receiveLock) {
            val prefs = Prefs(app)
            val ids = seen ?: AlertRules.SeenIds(prefs.seenIds).also { seen = it }
            if (!ids.add(line.id)) return
            val saved = ids.serialize()
            val message = Link.crypto?.open(line.message)?.let { Payload.parse(it) }
            val wake = wakeLock(app, "message").apply { acquire(30_000L) }
            main.post {
                try {
                    if (message != null) Inbox.handle(app, message, line.time * 1000)
                } finally {
                    // Saved only now: if the phone kills the app before this, the alert is fetched again.
                    prefs.seenIds = saved
                    if (line.time > prefs.lastMessageTime) prefs.lastMessageTime = line.time
                    // The alarm's player holds its own wake lock; this covers getting there.
                    main.postDelayed({ if (wake.isHeld) wake.release() }, 5_000L)
                }
            }
        }
    }

    private fun wakeLock(app: Context, tag: String): PowerManager.WakeLock =
        app.systemService<PowerManager>().newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mt5pcalarm:$tag").apply {
            setReferenceCounted(false)
        }

    private fun describe(e: Exception): String =
        e.javaClass.simpleName + (e.message?.let { ": " + it.replace(Link.topic, "…").take(90) } ?: "")

    private fun setState(newState: State) {
        if (state == newState) return
        state = newState
        stateSince = now()
        Events.changed()
    }

    /** A new or unblocked network: whatever was open is dead, so connect and fetch at once. */
    private fun registerNetworkCallback(app: Context) {
        if (networkCallbackRegistered) return
        networkCallbackRegistered = true
        try {
            app.systemService<ConnectivityManager>().registerDefaultNetworkCallback(
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        val changed = when (state) {
                            State.WAITING -> true
                            State.CONNECTED -> network != connectedNetwork
                            else -> false
                        }
                        if (changed) {
                            restart(app, "network changed")
                            poll(app)
                        }
                    }

                    override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                        if (blocked == blockedByPhone) return
                        blockedByPhone = blocked
                        Diary.add(app, if (blocked) "The phone BLOCKED this app's internet" else "Internet unblocked")
                        if (!blocked) {
                            restart(app, "internet unblocked")
                            poll(app)
                        }
                        Events.changed()
                    }

                    override fun onLost(network: Network) {
                        blockedByPhone = false
                        Diary.add(app, "Lost the network")
                        Events.changed()
                    }
                }
            )
        } catch (e: Exception) {
            networkCallbackRegistered = false
        }
    }
}
