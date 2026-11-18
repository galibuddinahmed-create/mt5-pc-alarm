package com.gahmed.mt5pcalarm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon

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
        val title = "⏰ " + when {
            alert.test -> "Test alarm"
            alert.chart.isNotEmpty() -> "${alert.program} · ${alert.chart}"
            alert.program.isNotEmpty() -> alert.program
            else -> "MT5 alert"
        }
        val text = alert.text.ifEmpty { "New MT5 alert" }
        val builder = Notification.Builder(context, CHANNEL_ALARMS)
            .setSmallIcon(R.drawable.ic_stat_alarm)
            .setColor(context.getColor(R.color.brand))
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
        return builder.build()
    }

    /** What the permanent status notification shows. Equal content means there's nothing to update. */
    data class LinkContent(val level: Health.Level, val title: String, val text: String, val details: String)

    fun linkContent(context: Context): LinkContent {
        val report = Health.report(context)
        val last = History.entries(context).firstOrNull()?.let {
            "Last alert: " + listOf(Times.stamp(context, it.time), it.terminal, it.source.substringBefore(" (").trim())
                .filter { part -> part.isNotEmpty() }.joinToString(" · ") +
                " – " + if (it.outcome.rings) "rang" else "didn't ring"
        }
        val details = (report.checks.map { it.line } + listOfNotNull(last)).joinToString("\n")
        return LinkContent(report.level, report.title, report.summary, details)
    }

    /**
     * The permanent status notification of [LinkService]: the title says whether the app is ready to ring,
     * the text the most important detail, and pulling it down shows the whole checklist.
     */
    fun link(context: Context, content: LinkContent = linkContent(context)): Notification {
        val color = when (content.level) {
            Health.Level.OK -> R.color.status_ok
            Health.Level.WARN -> R.color.status_warn
            Health.Level.BAD -> R.color.problem
        }
        return Notification.Builder(context, CHANNEL_LINK)
            .setSmallIcon(if (content.level == Health.Level.OK) R.drawable.ic_stat_alarm else R.drawable.ic_stat_warning)
            .setColor(context.getColor(color))
            .setContentTitle(content.title)
            .setContentText(content.text)
            .setStyle(Notification.BigTextStyle().bigText(content.details))
            .setShowWhen(false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(openAppIntent(context))
            .build()
    }

    /** One notification at a time; repeating the same problem doesn't beep again. */
    fun postProblem(context: Context, title: String, text: String) {
        val notification = Notification.Builder(context, CHANNEL_PROBLEMS)
            .setSmallIcon(R.drawable.ic_stat_alarm)
            .setColor(context.getColor(R.color.problem))
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_ERROR)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(openAppIntent(context))
            .build()
        manager(context).notify(ID_PROBLEM, notification)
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
