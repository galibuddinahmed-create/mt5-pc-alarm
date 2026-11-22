package com.gahmed.mt5pcalarm

import android.content.Context
import android.os.UserManager

/**
 * Where the app keeps its settings: storage that's readable right after a restart, before the phone's
 * PIN has been typed, so alarms also ring then. (It holds settings and recent alert texts, no keys.)
 */
object Storage {

    private var moved = false

    @Synchronized
    fun of(context: Context): Context {
        val app = context.applicationContext ?: context
        val device = app.createDeviceProtectedStorageContext()
        if (!moved && app.systemService<UserManager>().isUserUnlocked) {
            // Versions up to 1.0.6 kept the settings in ordinary storage. Once moved, this does nothing.
            device.moveSharedPreferencesFrom(app, Prefs.FILE)
            moved = true
        }
        return device
    }
}
