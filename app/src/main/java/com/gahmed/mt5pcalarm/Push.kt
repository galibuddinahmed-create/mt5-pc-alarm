package com.gahmed.mt5pcalarm

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * The way alerts come when the phone isn't on the PC's Wi-Fi (or the Wi-Fi link didn't confirm a message
 * within 2 seconds): Firebase Cloud Messaging, Google's push service (through Google Play services). An
 * alert goes as a high-priority message, which wakes the phone even in battery saver and Doze, from anywhere
 * with internet; check-ins go as normal ones. The app listens on a topic named from the link secret, and
 * tells the PC its own address (token) over the Wi-Fi link, so the PC can send straight to it.
 *
 * Set up from BuildConfig (the FCM_* build secrets), not google-services.json. Messages stay sealed with
 * the link key, so Firebase can't read them and nobody else can fake one.
 */
object Push {

    val isConfigured: Boolean =
        BuildConfig.FCM_APP_ID.isNotBlank() && BuildConfig.FCM_API_KEY.isNotBlank() && Link.crypto != null

    /** This phone's Firebase address, once known. */
    @Volatile
    var token: String? = null
        private set

    private const val RETRY_MS = 10 * 60_000L

    @Volatile
    private var lastAttempt = 0L

    /** Sets Firebase up and subscribes to the topic; tried again every 10 minutes until both worked. Main thread. */
    fun start(context: Context, now: Boolean = false) {
        if (!isConfigured) return
        val app = context.applicationContext
        val prefs = Prefs(app)
        if (token != null && prefs.pushSubscribed) return
        val time = SystemClock.elapsedRealtime()
        if (!now && lastAttempt != 0L && time - lastAttempt < RETRY_MS) return
        lastAttempt = time
        try {
            if (FirebaseApp.getApps(app).isEmpty()) {
                FirebaseApp.initializeApp(
                    app,
                    FirebaseOptions.Builder()
                        .setProjectId(BuildConfig.FCM_PROJECT_ID)
                        .setApplicationId(BuildConfig.FCM_APP_ID)
                        .setApiKey(BuildConfig.FCM_API_KEY)
                        .setGcmSenderId(BuildConfig.FCM_SENDER_ID)
                        .build(),
                )
            }
            val messaging = FirebaseMessaging.getInstance()
            if (!prefs.pushSubscribed) {
                messaging.subscribeToTopic(Link.crypto!!.pushTopic).addOnCompleteListener { task ->
                    if (task.isSuccessful) {
                        prefs.pushSubscribed = true
                        Diary.add(app, "Firebase backup ready")
                        Events.changed()
                    } else {
                        Diary.add(app, "Firebase backup not ready yet: ${task.exception?.javaClass?.simpleName}")
                    }
                }
            }
            if (token == null) {
                messaging.token.addOnCompleteListener { task ->
                    if (task.isSuccessful) tokenChanged(task.result)
                }
            }
        } catch (e: Exception) {
            Diary.add(app, "Firebase didn't start: ${e.javaClass.simpleName}")
        }
    }

    /** A new address: tell the PC over the Wi-Fi link (if linked; otherwise at the next link). */
    fun tokenChanged(newToken: String?) {
        if (newToken.isNullOrBlank() || newToken == token) return
        token = newToken
        DirectLink.sayHello()
        Events.changed()
    }
}

class PushService : FirebaseMessagingService() {

    private val main = Handler(Looper.getMainLooper())

    /** Runs on Firebase's own thread. */
    override fun onMessageReceived(message: RemoteMessage) {
        val app = applicationContext
        val json = message.data["m"]?.let { Link.crypto?.open(it) } ?: return
        // A high-priority message may start the service again, if the phone had stopped it.
        main.post { LinkService.start(app) }
        val sent = message.sentTime.takeIf { it > 0 } ?: System.currentTimeMillis()
        Delivery.deliver(app, Payload.parse(json), sent, "Firebase")
    }

    override fun onNewToken(token: String) {
        val app = applicationContext
        main.post {
            // A new address can mean the topic was forgotten too (Google Play services data cleared).
            Prefs(app).pushSubscribed = false
            Push.tokenChanged(token)
            Push.start(app, now = true)
        }
    }
}
