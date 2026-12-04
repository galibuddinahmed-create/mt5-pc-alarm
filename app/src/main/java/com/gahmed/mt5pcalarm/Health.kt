package com.gahmed.mt5pcalarm

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.PowerManager

/**
 * Answers "is the app working, connected, and ready to ring?" for the permanent notification and the
 * main screen. [evaluate] is plain Kotlin so the verdicts can be unit-tested; [report] gathers the facts.
 */
object Health {

    enum class Level { OK, WARN, BAD }

    class Check(val level: Level, val text: String, val hint: String? = null) {
        val line: String
            get() = when (level) {
                Level.OK -> "✅ "
                Level.WARN -> "⚠️ "
                Level.BAD -> "❌ "
            } + text
    }

    class Report(val level: Level, val title: String, val summary: String, val checks: List<Check>) {
        /** What to do about each problem, for the main screen. */
        val hints: List<String>
            get() = checks.filter { it.level != Level.OK }.mapNotNull { it.hint }
    }

    /**
     * How an alert would reach the phone now: [WIFI] straight from the PC; otherwise through Google
     * ([FIREBASE], once set up), which needs internet. [WIFI_ONLY]: a build without Firebase, not linked.
     */
    enum class Connection { WIFI, FIREBASE, FIREBASE_STARTING, WIFI_ONLY, NO_INTERNET, STOPPED, NOT_LINKED }

    /** The PC checks in every 15 minutes; after this long without one it's probably off, asleep or offline. */
    const val PC_QUIET_MS = 35 * 60_000L

    class Facts(
        val connection: Connection,
        val alarmsEnabled: Boolean,
        /** "07:00" while quiet hours are on, otherwise null. */
        val quietUntil: String?,
        val alarmVolume: Int,
        val alarmVolumeMax: Int,
        val dndBlocksAlarms: Boolean,
        val popupAllowed: Boolean,
        val batteryUnrestricted: Boolean,
        val pcLastSeen: Long,
        /** "on", or what the PC said last: "sleep", "shutdown", "logoff", "closed" (you quit MT5 PC Alarm). */
        val pcState: String,
        val openTerminals: List<String>,
        val mutedTerminals: Set<String>,
        val now: Long,
        val stamp: (Long) -> String,
        val backgroundRestricted: Boolean = false,
        /** The phone keeps this app off the internet: no Wi-Fi link (Firebase still gets through). */
        val internetBlocked: Boolean = false,
        /** Android 17+: whether the user let the app talk to devices on the Wi-Fi (the PC). */
        val wifiAllowed: Boolean = true,
        /** Firebase: subscribed or not; null = this build has none. */
        val pushReady: Boolean? = null,
    )

    fun report(context: Context): Report = evaluate(gather(context))

    fun evaluate(f: Facts): Report {
        val connection = when (f.connection) {
            Connection.WIFI -> Check(Level.OK, "Connected to your PC over Wi-Fi – alerts are instant")
            Connection.FIREBASE -> Check(Level.OK, "Connected through Google (Firebase) – alerts in a second or two")
            Connection.FIREBASE_STARTING -> Check(
                Level.WARN, "Connecting to Google (Firebase)…",
                "It needs internet and Google Play services. If this lasts more than a few minutes, open the app " +
                    "again, or connect to your PC's Wi-Fi.",
            )
            Connection.WIFI_ONLY -> Check(
                Level.WARN, "Waiting for your PC on the Wi-Fi",
                "This copy of the app only gets alerts on your PC's Wi-Fi. Install the app again from the Releases link.",
            )
            Connection.NO_INTERNET -> Check(
                Level.BAD, "No internet on this phone",
                "Turn on Wi-Fi or mobile data. Alerts sent meanwhile still arrive when it's back (up to 12 hours).",
            )
            Connection.STOPPED -> Check(
                Level.BAD, "The connection isn't running",
                "Open the app. If it keeps stopping, go through the Phone setup guide (Autostart, Battery saver, " +
                    "Lock in Recents).",
            )
            Connection.NOT_LINKED -> Check(
                Level.BAD, "This copy of the app isn't linked to your PC",
                "Install the app again from the Releases link.",
            )
        }

        val seen = f.pcLastSeen
        // A PC that's linked over the Wi-Fi is on, whatever it said last.
        val onWifi = f.connection == Connection.WIFI
        val pcFresh = onWifi || seen > 0 && f.now - seen <= PC_QUIET_MS && f.pcState == "on"
        val pc = when {
            onWifi -> Check(Level.OK, "PC on – linked over Wi-Fi")
            seen == 0L -> Check(
                Level.WARN, "PC: not heard from yet",
                "Turn the PC on and log in to Windows. It checks in within a minute.",
            )
            f.pcState == "sleep" -> Check(
                Level.WARN, "PC went to sleep at ${f.stamp(seen)}", "Alerts start again when the PC wakes up.",
            )
            f.pcState == "shutdown" -> Check(
                Level.WARN, "PC was shut down at ${f.stamp(seen)}",
                "Alerts start again when you turn the PC on and log in.",
            )
            f.pcState == "logoff" -> Check(
                Level.WARN, "You logged off Windows at ${f.stamp(seen)}", "Log in to Windows on the PC to get alerts.",
            )
            f.pcState == "closed" -> Check(
                Level.WARN, "MT5 PC Alarm was closed on the PC at ${f.stamp(seen)}",
                "Start it again on the PC: double-click “MT5 PC Alarm” on the desktop.",
            )
            pcFresh -> Check(Level.OK, "PC on – checked in ${f.stamp(seen)}")
            else -> Check(
                Level.WARN, "PC: no check-in since ${f.stamp(seen)} – off, asleep or offline?",
                "If the PC is on and online, look for the MT5 PC Alarm bell by the PC's clock (green = working). " +
                    "If it isn't there, double-click “MT5 PC Alarm” on the PC's desktop.",
            )
        }

        val ringing = f.openTerminals.filter { it !in f.mutedTerminals }
        val mt5: Check? = if (!pcFresh) null else when {
            f.openTerminals.isEmpty() -> Check(
                Level.WARN, "No MT5 open on the PC", "Open MT5 on the PC – alerts only come from MT5s that are open.",
            )
            ringing.isEmpty() -> Check(
                Level.WARN, "MT5 open (${f.openTerminals.joinToString(", ")}) but switched off in Settings",
                "Switch it on in Settings → Which MT5s ring.",
            )
            else -> Check(Level.OK, "MT5 open: " + ringing.joinToString(", "))
        }

        val alarm = when {
            !f.alarmsEnabled -> Check(
                Level.BAD, "Alarms are switched off", "Switch on “Ring alarms for MT5 alerts” on the main screen.",
            )
            f.alarmVolume == 0 -> Check(
                Level.BAD, "Alarm volume is at zero – the alarm would be silent",
                "Turn up the alarm volume in your phone's Sound settings.",
            )
            f.dndBlocksAlarms -> Check(
                Level.BAD, "Do Not Disturb is blocking alarms",
                "Turn off Do Not Disturb, or allow alarms in its settings.",
            )
            f.quietUntil != null -> Check(
                Level.WARN, "Quiet hours until ${f.quietUntil} – alerts are listed but don't ring",
            )
            else -> Check(Level.OK, "Alarm ready – alarm volume ${f.alarmVolume} of ${f.alarmVolumeMax}")
        }

        // Linked over the Wi-Fi: Firebase is the backup, for when the phone leaves it. Otherwise the connection
        // line above already says how Firebase is.
        val push = if (!onWifi) null else when (f.pushReady) {
            null -> null
            true -> Check(Level.OK, "Backup through Google (Firebase) ready")
            false -> Check(
                Level.WARN, "Backup through Google (Firebase) not set up yet",
                "It sets itself up when the phone has internet and Google Play services. Opening the app tries again.",
            )
        }

        val extras = listOfNotNull(
            push,
            if (f.popupAllowed) null else Check(
                Level.WARN, "The “Stop alarm” pop-up is blocked",
                "Allow MT5 PC Alarm's notifications (Phone setup guide, step 1). The alarm still rings; open the " +
                    "app to stop it.",
            ),
            if (f.batteryUnrestricted) null else Check(
                Level.BAD, "Battery optimisation is on – alarms can fail in battery saver",
                "Phone setup guide → Turn off battery optimisation.",
            ),
            if (!f.backgroundRestricted) null else Check(
                Level.BAD, "The phone restricts this app in the background",
                "Phone setup guide → Battery saver: No restrictions.",
            ),
            if (!f.internetBlocked || onWifi) null else Check(
                Level.WARN, "The phone blocks this app's internet – no Wi-Fi link to your PC",
                "Phone setup guide → Battery saver: No restrictions, and Allow Wi-Fi and mobile data.",
            ),
            if (f.wifiAllowed) null else Check(
                Level.WARN, "Not allowed to reach your PC over Wi-Fi – alerts come over the internet",
                "Phone setup guide → Allow devices on your Wi-Fi.",
            ),
        )
        val unsafe = extras.any { it.level == Level.BAD }

        val checks = listOfNotNull(connection, pc, mt5, alarm) + extras
        // The Firebase line is shown green when it's ready; only the ones that aren't count as warnings.
        val warnings = extras.count { it.level != Level.OK }

        val level: Level
        val title: String
        when {
            connection.level == Level.BAD -> {
                level = Level.BAD
                title = when (f.connection) {
                    Connection.NO_INTERNET -> "❌ Not connected – no internet"
                    else -> "❌ Not connected"
                }
            }
            connection.level != Level.OK -> {
                level = Level.WARN
                title = "⏳ Connecting – not ready yet"
            }
            alarm.level == Level.BAD -> {
                level = Level.BAD
                title = "❌ Won't ring – " + when {
                    !f.alarmsEnabled -> "alarms switched off"
                    f.alarmVolume == 0 -> "alarm volume is 0"
                    else -> "Do Not Disturb"
                }
            }
            unsafe -> {
                level = Level.BAD
                title = "❌ May miss alarms – tap to fix"
            }
            alarm.level != Level.OK -> {
                level = Level.WARN
                title = "🌙 Quiet hours until ${f.quietUntil}"
            }
            pc.level != Level.OK -> {
                level = Level.WARN
                title = "⚠️ Phone ready – " + when {
                    seen == 0L -> "waiting for your PC"
                    f.pcState == "sleep" -> "PC asleep"
                    f.pcState == "shutdown" -> "PC shut down"
                    f.pcState == "logoff" -> "logged off on PC"
                    f.pcState == "closed" -> "PC app closed"
                    else -> "PC offline?"
                }
            }
            mt5 != null && mt5.level != Level.OK -> {
                level = Level.WARN
                title = if (f.openTerminals.isEmpty()) "⚠️ Phone ready – no MT5 open" else "⚠️ Phone ready – MT5 switched off"
            }
            warnings > 0 -> {
                level = Level.WARN
                title = "✅ Ready – $warnings " + (if (warnings > 1) "warnings" else "warning")
            }
            else -> {
                level = Level.OK
                title = "✅ Ready – MT5 alerts will ring"
            }
        }

        val summary = checks.firstOrNull { it.level != Level.OK }?.text
            ?: listOfNotNull(pc.text, mt5?.text).joinToString(" · ")
        return Report(level, title, summary, checks)
    }

    private fun gather(context: Context): Facts {
        val prefs = Prefs(context)
        val now = System.currentTimeMillis()
        val audio = context.systemService<AudioManager>()
        val blocked = Net.isBlocked(context)
        val connection = when {
            !Link.isConfigured -> Connection.NOT_LINKED
            DirectLink.isLinked() -> Connection.WIFI
            !LinkService.isRunning -> Connection.STOPPED
            // Blocked: Google Play services still gets Firebase messages through.
            !blocked && !Net.hasInternet(context) -> Connection.NO_INTERNET
            !Push.isConfigured -> Connection.WIFI_ONLY
            prefs.pushSubscribed -> Connection.FIREBASE
            else -> Connection.FIREBASE_STARTING
        }
        return Facts(
            connection = connection,
            alarmsEnabled = prefs.alarmsEnabled,
            quietUntil = if (prefs.isQuietNow()) Times.ofDay(context, prefs.quietEnd) else null,
            alarmVolume = audio.getStreamVolume(AudioManager.STREAM_ALARM),
            alarmVolumeMax = audio.getStreamMaxVolume(AudioManager.STREAM_ALARM),
            dndBlocksAlarms = dndBlocksAlarms(context),
            popupAllowed = Notifier.notificationsAllowed(context),
            batteryUnrestricted = context.systemService<PowerManager>().isIgnoringBatteryOptimizations(context.packageName),
            pcLastSeen = prefs.pcLastSeen,
            pcState = prefs.pcState,
            openTerminals = prefs.pcTerminals.filter { it.open }.map { it.name },
            mutedTerminals = prefs.knownTerminals.filter { prefs.isMuted(it) }.toSet(),
            now = now,
            stamp = { Times.stamp(context, it) },
            backgroundRestricted = Build.VERSION.SDK_INT >= 28 &&
                context.systemService<ActivityManager>().isBackgroundRestricted,
            internetBlocked = blocked,
            wifiAllowed = DirectLink.localNetworkAllowed(context),
            pushReady = if (Push.isConfigured) prefs.pushSubscribed else null,
        )
    }

    /** Do Not Disturb set to "Total silence", or to "Priority only" without alarms. */
    private fun dndBlocksAlarms(context: Context): Boolean = try {
        val nm = Notifier.manager(context)
        when (nm.currentInterruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_NONE -> true
            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> Build.VERSION.SDK_INT >= 28 &&
                (nm.notificationPolicy.priorityCategories and NotificationManager.Policy.PRIORITY_CATEGORY_ALARMS) == 0
            else -> false
        }
    } catch (e: Exception) {
        false
    }
}
