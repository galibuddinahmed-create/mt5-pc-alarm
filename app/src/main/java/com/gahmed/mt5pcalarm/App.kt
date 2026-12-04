package com.gahmed.mt5pcalarm

import android.app.Application
import android.os.Handler
import android.os.Looper

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Events.appContext = this
        Notifier.ensureChannels(this)
        Diary.noteLastExit(this)
        Watchdog.schedule(this)
        LinkService.start(this)
        Push.start(this)
    }
}

/** Lets the open screen and the permanent notification redraw when something changes in the background. */
object Events {
    private val main = Handler(Looper.getMainLooper())

    /** Set by the screen that's open. Always called on the main thread. */
    var onChange: (() -> Unit)? = null

    var appContext: android.content.Context? = null

    /** Safe to call from any thread. */
    fun changed() {
        main.post {
            onChange?.invoke()
            appContext?.let { LinkService.refresh(it) }
        }
    }
}
