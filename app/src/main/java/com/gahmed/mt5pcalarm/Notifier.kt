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
            NotificationChannel(CHANNEL_LINK, "Connection to your PC", NotificationManager.IMPORTANCE_LOW).apply {
                description = "The small permanent notification that keeps the connection to your PC open"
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
            else -> alert.program.ifEmpty { "MT5 alert" }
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

    /** The always-on notification of [LinkService]. */
    fun link(context: Context): Notification {
        val prefs = Prefs(context)
        val title = when {
            !Link.isConfigured -> "Not linked to a PC"
            Relay.state == Relay.State.CONNECTED ->
                if (prefs.alarmsEnabled) "Waiting for MT5 alerts from your PC" else "Connected – alarms are switched off"
            !Relay.hasInternet(context) -> "No internet – will reconnect"
            else -> "Connecting…"
        }
        return Notification.Builder(context, CHANNEL_LINK)
            .setSmallIcon(R.drawable.ic_stat_alarm)
            .setColor(context.getColor(R.color.brand))
            .setContentTitle(title)
            .setContentText(Status.pcShort(context))
            .setShowWhen(false)
            .setOngoing(true)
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
