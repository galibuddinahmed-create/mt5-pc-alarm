package com.gahmed.mt5pcalarm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan

object Notifier {

    const val CHANNEL_ALARMS = "mt5_alarms"
    const val CHANNEL_LINK = "link"
    const val CHANNEL_PROBLEMS = "problems"

    const val ID_LINK = 1
    const val ID_RINGING = 2
    const val ID_PROBLEM = 3

    fun manager(context: Context): NotificationManager = context.systemService<NotificationManager>()

    fun ensureChannels(context: Context) {
        val nm = manager(context)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ALARMS, "MT5 alarms", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "The pop-up with “Stop alarm” while an alarm rings. The alarm sound and " +
                    "vibration come from the app itself, at your alarm volume."
                setSound(null, null)
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_LINK, "Status", NotificationManager.IMPORTANCE_LOW).apply {
                description = "The permanent notification showing whether the app is connected and ready to ring. " +
                    "It also keeps the connection to your PC open."
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_PROBLEMS, "Problems", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Tells you if MT5 PC Alarm can't stay connected"
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )
    }

    fun notificationsAllowed(context: Context): Boolean {
        val nm = manager(context)
        if (!nm.areNotificationsEnabled()) return false
        val channel = nm.getNotificationChannel(CHANNEL_ALARMS)
        return channel == null || channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    /** Shown while an alarm rings: “Stop alarm”, swiping it away or tapping it (opens the app) silences it. */
    fun ringing(context: Context, alert: PcAlert, count: Int): Notification {
        val stop = stopIntent(context)
        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(context, R.drawable.ic_stat_alarm), "Stop alarm", stop,
        ).build()
        val title = when {
            alert.test -> "Test alarm"
            alert.chart.isNotEmpty() -> "${alert.program} · ${alert.chart}"
            alert.program.isNotEmpty() -> alert.program
            else -> "MT5 alert"
        }
        val text = alert.text.ifEmpty { "New MT5 alert" }
        val builder = Notification.Builder(context, CHANNEL_ALARMS)
            .setSmallIcon(R.drawable.ic_stat_alarm)
            .setColor(context.getColor(R.color.notif_bad))
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSubText(if (count > 1) "${alert.terminal} · $count alerts" else alert.terminal)
            .setWhen(alert.time)
            .setShowWhen(true)
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .addAction(stopAction)
            .setDeleteIntent(stop)
            .setContentIntent(openAppIntent(context))
        statusBadgeBitmap(context, Health.Level.BAD)?.let { builder.setLargeIcon(it) }
        return builder.build()
    }

    data class LinkRow(val level: Health.Level, val label: String, val value: String)

    /** What the permanent status notification shows. Equal content means there's nothing to update. */
    data class LinkContent(
        val level: Health.Level,
        val title: String,
        val subtitle: String,
        val subText: String,
        val rows: List<LinkRow>,
        val lastAlert: String?,
        val needsFix: Boolean,
    )

    fun linkContent(context: Context): LinkContent {
        val report = Health.report(context)
        val title = stripLeadingStatusEmoji(report.title)
        val route = context.routeBadge(report)
        val quietActive = report.checks.any { it.text.startsWith("Quiet hours until ") }
        val subText = if (quietActive) "$route · Quiet hours" else route
        val rows = report.checks.map { mapCheckToRow(it) }

        val subtitle = if (report.level != Health.Level.OK) {
            report.summary
        } else {
            val mt5 = rows.firstOrNull { it.label == "MT5" }?.value
            val alarm = rows.firstOrNull { it.label == "Alarm" }?.value
            listOfNotNull(mt5, alarm).joinToString(" · ").ifEmpty { report.summary }
        }

        val lastAlert = History.entries(context).firstOrNull()?.let { entry ->
            val who = listOf(
                Times.stamp(context, entry.time),
                if (entry.test) "Test" else entry.terminal,
                entry.source.substringBefore(" (").trim(),
            ).filter { it.isNotEmpty() }.joinToString(" · ")
            val outcome = if (entry.outcome.rings) "Rang" else "Didn't ring"
            "$who · $outcome"
        }

        return LinkContent(
            level = report.level,
            title = title,
            subtitle = subtitle,
            subText = subText,
            rows = rows,
            lastAlert = lastAlert,
            needsFix = report.hints.isNotEmpty(),
        )
    }

    private fun mapCheckToRow(check: Health.Check): LinkRow {
        val t = check.text
        return when {
            t.startsWith("Connected to your PC over Wi-Fi") -> LinkRow(check.level, "Link", "Wi-Fi · instant")
            t.startsWith("Connected through Google (Firebase)") -> LinkRow(check.level, "Link", "Firebase · 1–2s")
            t.startsWith("Connecting to Google (Firebase)") -> LinkRow(check.level, "Link", "Connecting to Firebase…")
            t.startsWith("Waiting for your PC on the Wi-Fi") -> LinkRow(check.level, "Link", "Waiting on Wi-Fi")
            t.startsWith("No internet on this phone") -> LinkRow(check.level, "Link", "No internet")
            t.startsWith("The connection isn't running") -> LinkRow(check.level, "Link", "Service stopped")
            t.startsWith("This copy of the app isn't linked") -> LinkRow(check.level, "Link", "Not linked to PC")

            t == "PC on – linked over Wi-Fi" -> LinkRow(check.level, "PC", "Online · linked over Wi-Fi")
            t == "PC: not heard from yet" -> LinkRow(check.level, "PC", "Not heard from yet")
            t.startsWith("PC went to sleep at ") -> LinkRow(check.level, "PC", "Asleep since ${t.removePrefix("PC went to sleep at ")}")
            t.startsWith("PC was shut down at ") -> LinkRow(check.level, "PC", "Shut down at ${t.removePrefix("PC was shut down at ")}")
            t.startsWith("You logged off Windows at ") -> LinkRow(check.level, "PC", "Logged off at ${t.removePrefix("You logged off Windows at ")}")
            t.startsWith("MT5 PC Alarm was closed on the PC at ") -> LinkRow(check.level, "PC", "PC app closed at ${t.removePrefix("MT5 PC Alarm was closed on the PC at ")}")
            t.startsWith("PC on – checked in ") -> LinkRow(check.level, "PC", "Online · checked in ${t.removePrefix("PC on – checked in ")}")
            t.startsWith("PC: no check-in since ") -> {
                val time = t.removePrefix("PC: no check-in since ").substringBefore(" –")
                LinkRow(check.level, "PC", "No check-in since $time")
            }

            t == "No MT5 open on the PC" -> LinkRow(check.level, "MT5", "None open on PC")
            t.startsWith("MT5 open (") && "switched off" in t -> LinkRow(check.level, "MT5", "Open, switched off in Settings")
            t.startsWith("MT5 open: ") -> LinkRow(check.level, "MT5", t.removePrefix("MT5 open: "))

            t == "Alarms are switched off" -> LinkRow(check.level, "Alarm", "Switched off")
            t.startsWith("Alarm volume is at zero") -> LinkRow(check.level, "Alarm", "Volume is 0 (silent)")
            t.startsWith("Do Not Disturb is blocking alarms") -> LinkRow(check.level, "Alarm", "Blocked by Do Not Disturb")
            t.startsWith("Quiet hours until ") -> LinkRow(check.level, "Alarm", t.substringBefore(" –"))
            t.startsWith("Alarm ready – alarm ") -> {
                val vol = t.removePrefix("Alarm ready – alarm ").replaceFirstChar { it.uppercase() }
                LinkRow(check.level, "Alarm", vol)
            }

            t == "Backup through Google (Firebase) ready" -> LinkRow(check.level, "Backup", "Firebase ready")
            t.startsWith("Backup through Google (Firebase)") -> LinkRow(check.level, "Backup", "Firebase not ready")

            else -> LinkRow(check.level, "Check", t)
        }
    }

    /**
     * The permanent status notification of [LinkService]: the title says whether the app is ready to ring,
     * the text shows the key summary, and pulling it down shows structured status rows.
     */
    fun link(context: Context, content: LinkContent = linkContent(context)): Notification {
        val accent = context.getColor(
            when (content.level) {
                Health.Level.OK -> R.color.notif_ok
                Health.Level.WARN -> R.color.notif_warn
                Health.Level.BAD -> R.color.notif_bad
            }
        )
        val style = Notification.InboxStyle()
            .setBigContentTitle(content.title)
            .setSummaryText(content.subText)

        for (row in content.rows) {
            val dotColor = context.getColor(
                when (row.level) {
                    Health.Level.OK -> R.color.notif_dot_ok
                    Health.Level.WARN -> R.color.notif_dot_warn
                    Health.Level.BAD -> R.color.notif_dot_bad
                }
            )
            style.addLine(styledRow("● ", dotColor, row.label, row.value))
        }
        content.lastAlert?.let { last ->
            style.addLine(styledRow("○ ", context.getColor(R.color.notif_dot_muted), "Last", last))
        }

        val builder = Notification.Builder(context, CHANNEL_LINK)
            .setSmallIcon(if (content.level == Health.Level.OK) R.drawable.ic_stat_alarm else R.drawable.ic_stat_warning)
            .setColor(accent)
            .setSubText(content.subText)
            .setContentTitle(content.title)
            .setContentText(content.subtitle)
            .setStyle(style)
            .setShowWhen(false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(openAppIntent(context))

        statusBadgeBitmap(context, content.level)?.let { builder.setLargeIcon(it) }

        if (content.needsFix) {
            val fixAction = Notification.Action.Builder(
                Icon.createWithResource(context, R.drawable.ic_stat_warning),
                "View fix",
                openAppIntent(context),
            ).build()
            builder.addAction(fixAction)
        }

        return builder.build()
    }

    private fun styledRow(dot: String, dotColor: Int, label: String, value: String): CharSequence {
        val sb = SpannableStringBuilder()
        sb.append(dot)
        sb.setSpan(ForegroundColorSpan(dotColor), 0, dot.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val labelStart = sb.length
        sb.append(label)
        sb.setSpan(StyleSpan(Typeface.BOLD), labelStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.append("  ")
        sb.append(value)
        return sb
    }

    /** Crisp circular status badge for Notification largeIcon; safe to return null in Direct Boot if needed. */
    private fun statusBadgeBitmap(context: Context, level: Health.Level): Bitmap? = try {
        val sizePx = context.dp(48).coerceAtLeast(48)
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val bgColor = context.getColor(
            when (level) {
                Health.Level.OK -> R.color.notif_ok
                Health.Level.WARN -> R.color.notif_warn
                Health.Level.BAD -> R.color.notif_bad
            }
        )
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bgColor }
        val r = sizePx / 2f
        canvas.drawCircle(r, r, r, paint)

        val iconRes = when (level) {
            Health.Level.OK -> R.drawable.ic_bell_ring
            Health.Level.WARN -> R.drawable.ic_warning_circle
            Health.Level.BAD -> R.drawable.ic_error_circle
        }
        val drawable = context.getDrawable(iconRes)?.mutate()
        if (drawable != null) {
            drawable.setTint(Color.WHITE)
            val pad = (sizePx * 0.24f).toInt()
            drawable.setBounds(pad, pad, sizePx - pad, sizePx - pad)
            drawable.draw(canvas)
        }
        bitmap
    } catch (_: Exception) {
        null
    }

    /** One notification at a time; repeating the same problem doesn't beep again. */
    fun postProblem(context: Context, title: String, text: String) {
        val openAction = Notification.Action.Builder(
            Icon.createWithResource(context, R.drawable.ic_stat_warning),
            "Open app",
            openAppIntent(context),
        ).build()
        val builder = Notification.Builder(context, CHANNEL_PROBLEMS)
            .setSmallIcon(R.drawable.ic_stat_alarm)
            .setColor(context.getColor(R.color.notif_bad))
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_ERROR)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(openAction)
            .setContentIntent(openAppIntent(context))
        statusBadgeBitmap(context, Health.Level.BAD)?.let { builder.setLargeIcon(it) }
        manager(context).notify(ID_PROBLEM, builder.build())
    }

    fun clearProblem(context: Context) = manager(context).cancel(ID_PROBLEM)

    /** Opening the app also stops a ringing alarm. */
    fun openAppIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            context, 10, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun stopIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context, 20,
            Intent(context, StopAlarmReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
}
