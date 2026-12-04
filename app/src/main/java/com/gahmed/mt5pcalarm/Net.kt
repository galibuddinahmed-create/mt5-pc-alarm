package com.gahmed.mt5pcalarm

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper

/** The private link to the PC: built into the app from the same values as the PC's link.txt. */
object Link {
    val topic: String = BuildConfig.LINK_TOPIC
    val crypto: LinkCrypto? = LinkCrypto.parseSecret(BuildConfig.LINK_KEY)?.let { LinkCrypto(it) }
    val isConfigured: Boolean = topic.isNotBlank() && crypto != null
}

/**
 * Whether the phone has internet, and what Android says when networks come and go. Alerts arrive by the
 * Wi-Fi link (needs this app's own network access, to the PC on the Wi-Fi) or by Firebase (Google Play
 * services receives those for the app, so they come even when the phone keeps this app off the internet).
 */
object Net {

    private val main = Handler(Looper.getMainLooper())

    /** The phone has internet, but Android or HyperOS keeps this app from using it. */
    @Volatile
    private var blockedByPhone = false
    private var watching = false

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

    /** A new network: listen on it for the PC, and finish setting up Firebase if that was waiting for it. */
    fun watch(context: Context) {
        if (watching) return
        watching = true
        val app = context.applicationContext
        try {
            app.systemService<ConnectivityManager>().registerDefaultNetworkCallback(
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        main.post {
                            DirectLink.ensure(app)
                            Push.start(app, now = true)
                        }
                        Events.changed()
                    }

                    override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                        if (blocked == blockedByPhone) return
                        blockedByPhone = blocked
                        Diary.add(app, if (blocked) "The phone BLOCKED this app's internet" else "Internet unblocked")
                        if (!blocked) main.post { DirectLink.ensure(app) }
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
            watching = false
        }
    }
}
