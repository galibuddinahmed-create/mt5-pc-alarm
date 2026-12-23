package com.gahmed.mt5pcalarm

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager

/**
 * Where messages from the PC come in, whichever way they travelled (Wi-Fi link, backup route). The PC
 * sends each message every way it can, with the same "mid", so this acts on each one once: whichever copy
 * is first. A mid is remembered only after the message has been handled, so one lost to the phone killing
 * the app is acted on when the next copy arrives.
 */
object Delivery {

    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var mids: AlertRules.SeenIds? = null

    /** [after] runs on the main thread once the message was handled or found to be a copy. */
    fun deliver(app: Context, message: PcMessage?, receivedAt: Long, route: String, after: (() -> Unit)? = null) {
        synchronized(lock) {
            val prefs = Prefs(app)
            val seen = mids ?: AlertRules.SeenIds(prefs.seenMids).also { mids = it }
            val mid = message?.mid
            val fresh = message != null && (mid == null || seen.add(mid))
            val saved = seen.serialize()
            val wake = app.systemService<PowerManager>()
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mt5pcalarm:message")
                .apply { setReferenceCounted(false); acquire(30_000L) }
            main.post {
                try {
                    if (fresh && message is PcMessage.Alerts) Diary.add(app, "Alert came by $route")
                    if (fresh) {
                        Inbox.handle(app, message!!, receivedAt)
                        if (mid != null) prefs.seenMids = saved
                    }
                } finally {
                    after?.invoke()
                    // The alarm's player holds its own wake lock; this covers getting there.
                    main.postDelayed({ if (wake.isHeld) wake.release() }, 5_000L)
                }
            }
        }
    }
}
