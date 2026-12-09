package com.gahmed.mt5pcalarm

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView

/**
 * First-launch checklist: everything Android (and Xiaomi in particular) needs so the app stays
 * connected to the PC with the screen off and rings straight away.
 */
class SetupActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var column: LinearLayout
    private lateinit var progressLabel: TextView
    private lateinit var progressBar: ProgressBar
    private val refreshers = mutableListOf<() -> Unit>()
    private val autoChecks = mutableListOf<() -> Boolean>()

    private val isXiaomi: Boolean
        get() = listOf(Build.MANUFACTURER, Build.BRAND).any {
            it.lowercase() in setOf("xiaomi", "redmi", "poco")
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(32))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(getColor(R.color.bg_canvas))
            clipToPadding = false
            isFillViewport = true
            addView(column)
        }
        setContentView(scroll)
        scroll.padForSystemBars()

        addTopBar()
        addSummaryCard()

        var n = 1
        step(n++, "Allow notifications", "Lets the app show the “Stop alarm” pop-up while it rings.",
            { Notifier.notificationsAllowed(this) },
            "Allow notifications" to { requestNotifications() })
        step(n++, "Turn off battery optimisation", "Tap the button, then choose “Allow”.",
            { ignoringBatteryOptimizations() },
            "Turn off optimisation" to { requestBatteryExemption() })
        if (Build.VERSION.SDK_INT >= 37) {
            step(n++, "Allow devices on your Wi-Fi",
                "Lets the app talk to your PC straight over the Wi-Fi, so alerts arrive instantly – even when " +
                    "the internet is down. Tap the button and choose “Allow”.",
                { DirectLink.localNetworkAllowed(this) },
                "Allow" to { requestLocalNetwork() })
        }
        if (Build.VERSION.SDK_INT == 31 || Build.VERSION.SDK_INT == 32) {
            step(n++, "Allow alarms & reminders",
                "Lets the app check its connection every minute, even while the phone sleeps.",
                { canScheduleExactAlarms() },
                "Open the setting" to { openExactAlarmSettings() })
        }

        if (isXiaomi) {
            step(n++, "Turn on Autostart",
                "Find “MT5 PC Alarm” and switch it on. Without Autostart, Xiaomi keeps the app off after a " +
                    "reboot and may not let it reconnect.",
                null,
                "Open Autostart" to { openXiaomiAutostart() })
            step(n++, "Battery saver: No restrictions",
                "The most important step. Choose “No restrictions”. “Battery saver (recommended)” stops alarms " +
                    "when the battery is low.",
                null,
                "Open the setting" to { openXiaomiAppBattery() },
                "Open App info instead" to { openAppDetails() })
            step(n++, "The phone's own battery saver",
                "Battery saver can stay in use. In its settings, if you see options to switch off mobile data " +
                    "or Wi-Fi, or to clear memory, when the phone locks, set them to “Never”. Don't use Ultra " +
                    "battery saver: it shuts down every app like this one.",
                null,
                "Open battery settings" to { openBatterySettings() })
            step(n++, "Pop-up and lock screen",
                "Tap “MT5 alarms” and switch on Floating notifications and Lock screen notifications, so you " +
                    "can tap “Stop alarm” straight away. Xiaomi turns these off for new apps.",
                null,
                "Open notification settings" to { openNotificationSettings() })
            step(n++, "Lock the app in Recents",
                "Open your recent apps, press and hold the MT5 PC Alarm card (or swipe it down) and tap the " +
                    "lock 🔒. Xiaomi then won't close it when it cleans up memory.",
                null)
        } else {
            step(n++, "Allow background activity",
                "On the App info screen open “Battery” and choose “Unrestricted” (or “No restrictions”). If " +
                    "your phone has an “Autostart” or “Allow background activity” switch, turn it on too.",
                null,
                "Open App info" to { openAppDetails() })
        }

        step(n++, "Allow Wi-Fi and mobile data",
            "The app talks to your PC over the Wi-Fi. Switch on background data and “Unrestricted data” (or " +
                "“Allow while Data saver is on”). If there is “Restrict data usage”, leave both Wi-Fi and mobile " +
                "data allowed.",
            null,
            "Open data settings" to { openDataSettings() })
        step(n++, "Turn up the alarm volume",
            "The alarm rings like an alarm clock, at your phone's alarm volume – even on silent. Make sure the " +
                "alarm volume slider isn't at zero.",
            { !Ringer.alarmVolumeIsOff(this) },
            "Open sound settings" to { openSoundSettings() })

        step(n, "Test it", getString(R.string.test_from_pc), null,
            "Test the alarm on this phone" to { ringTestAlarm() })

        column.addView(Button(this).apply {
            text = "Done"
            textSize = 15f
            isAllCaps = false
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(getColor(R.color.text_on_primary))
            setBackgroundResource(R.drawable.bg_btn_primary)
            stateListAnimator = null
            minHeight = dp(48)
            setOnClickListener {
                prefs.setupDone = true
                LinkService.start(this@SetupActivity)
                finish()
            }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(18)
        })

        // Android 13+: ask for notification permission straight away the first time.
        if (Build.VERSION.SDK_INT >= 33 && !prefs.notificationPermissionAsked &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            prefs.notificationPermissionAsked = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshAll()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshAll()
        LinkService.start(this)
    }

    private fun refreshAll() {
        refreshers.forEach { it() }
        val total = autoChecks.size.coerceAtLeast(1)
        val done = autoChecks.count { it() }
        progressBar.max = total
        progressBar.progress = done
        progressLabel.text = if (done == total) {
            "All $total automatic checks complete"
        } else {
            "$done of $total automatic checks complete"
        }
        progressLabel.setTextColor(getColor(if (done == total) R.color.status_ok else R.color.text_primary))
    }

    private fun addTopBar() {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(16)
            }
        }
        val back = ImageButton(this).apply {
            setBackgroundResource(R.drawable.bg_icon_btn)
            setImageResource(R.drawable.ic_back)
            setColorFilter(getColor(R.color.text_primary))
            contentDescription = "Back"
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
            setOnClickListener { finish() }
        }
        val title = TextView(this).apply {
            text = "Phone setup"
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(getColor(R.color.text_primary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = dp(12)
            }
        }
        bar.addView(back)
        bar.addView(title)
        column.addView(bar)
    }

    private fun addSummaryCard() {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(14)
            }
        }
        card.addView(TextView(this).apply {
            text = "MT5 PC Alarm stays connected to your PC all the time – straight over your Wi-Fi when the phone " +
                "is on the same Wi-Fi as the PC, through Google (Firebase) when it isn't – so an alert rings within " +
                "a second or two. Android phones hold back background apps to save battery – Xiaomi, Redmi and POCO " +
                "phones especially. Do each step below once.\n\nThe app doesn't need to read your notifications or " +
                "anything else on the phone."
            textSize = 14f
            setTextColor(getColor(R.color.text_secondary))
            setLineSpacing(dp(3).toFloat(), 1f)
        })
        card.addView(dividerView().apply {
            (layoutParams as LinearLayout.LayoutParams).apply {
                topMargin = dp(12)
                bottomMargin = dp(12)
            }
        })
        progressLabel = TextView(this).apply {
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(getColor(R.color.text_primary))
        }
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            progressDrawable = getDrawable(R.drawable.progress_setup)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(8)).apply {
                topMargin = dp(8)
            }
        }
        card.addView(progressLabel)
        card.addView(progressBar)
        column.addView(card)
    }

    private fun step(
        number: Int,
        title: String,
        body: String,
        isDone: (() -> Boolean)?,
        vararg buttons: Pair<String, () -> Unit>,
    ) {
        if (isDone != null) autoChecks += isDone

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(10)
            }
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val badge = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply {
                marginEnd = dp(10)
            }
        }
        val badgeNumber = TextView(this).apply {
            text = number.toString()
            textSize = 13f
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(getColor(R.color.text_secondary))
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        }
        val badgeCheck = ImageView(this).apply {
            setImageResource(R.drawable.ic_check_circle)
            setColorFilter(getColor(R.color.status_ok))
            layoutParams = FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
            visibility = View.GONE
        }
        badge.addView(badgeNumber)
        badge.addView(badgeCheck)

        val titleView = TextView(this).apply {
            text = title
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(getColor(R.color.text_primary))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }

        val pill = TextView(this).apply {
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(9), dp(3), dp(9), dp(3))
        }

        header.addView(badge)
        header.addView(titleView)
        header.addView(pill)
        card.addView(header)

        card.addView(TextView(this).apply {
            text = body
            textSize = 14f
            setTextColor(getColor(R.color.text_secondary))
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(8), 0, 0)
        })

        buttons.forEachIndexed { index, (label, action) ->
            val isPrimaryAction = index == 0
            card.addView(Button(this).apply {
                text = label
                textSize = 14f
                isAllCaps = false
                setTypeface(typeface, if (isPrimaryAction) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(getColor(if (isPrimaryAction) R.color.brand_text else R.color.text_secondary))
                setBackgroundResource(if (isPrimaryAction) R.drawable.bg_btn_tonal else R.drawable.bg_btn_outlined)
                stateListAnimator = null
                minHeight = dp(44)
                setPadding(dp(14), 0, dp(14), 0)
                setOnClickListener { action() }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(if (index == 0) 12 else 8)
            })
        }

        column.addView(card)

        val refresh = {
            when (isDone?.invoke()) {
                true -> {
                    badge.setBackgroundResource(R.drawable.bg_step_badge_done)
                    badgeNumber.visibility = View.GONE
                    badgeCheck.visibility = View.VISIBLE
                    pill.text = "Done"
                    pill.setTextColor(getColor(R.color.status_ok))
                    pill.setBackgroundResource(R.drawable.bg_chip_ok)
                }
                false -> {
                    badge.setBackgroundResource(R.drawable.bg_step_badge)
                    badgeNumber.visibility = View.VISIBLE
                    badgeCheck.visibility = View.GONE
                    pill.text = "Needed"
                    pill.setTextColor(getColor(R.color.status_warn))
                    pill.setBackgroundResource(R.drawable.bg_chip_warn)
                }
                null -> {
                    badge.setBackgroundResource(R.drawable.bg_step_badge)
                    badgeNumber.visibility = View.VISIBLE
                    badgeCheck.visibility = View.GONE
                    pill.text = "Manual"
                    pill.setTextColor(getColor(R.color.text_secondary))
                    pill.setBackgroundResource(R.drawable.bg_chip)
                }
            }
        }
        refresh()
        refreshers += refresh
    }

    private fun requestNotifications() {
        if (Notifier.notificationsAllowed(this)) {
            toast("Already allowed ✓")
            return
        }
        if (Build.VERSION.SDK_INT >= 33 && !prefs.notificationPermissionAsked &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            prefs.notificationPermissionAsked = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        } else {
            openNotificationSettings()
        }
    }

    private fun requestLocalNetwork() {
        if (DirectLink.localNetworkAllowed(this)) {
            toast("Already allowed ✓")
            return
        }
        if (!prefs.localNetworkAsked || shouldShowRequestPermissionRationale(DirectLink.LOCAL_NETWORK)) {
            prefs.localNetworkAsked = true
            requestPermissions(arrayOf(DirectLink.LOCAL_NETWORK), REQUEST_LOCAL_NETWORK)
        } else {
            toast("On the App info screen open Permissions and allow “Nearby devices” or “Local network”.")
            openAppDetails()
        }
    }

    private fun ignoringBatteryOptimizations(): Boolean =
        systemService<PowerManager>().isIgnoringBatteryOptimizations(packageName)

    private fun requestBatteryExemption() {
        if (ignoringBatteryOptimizations()) {
            toast("Already done ✓")
            return
        }
        val ask = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        if (!tryStart(ask)) tryStart(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }

    private fun canScheduleExactAlarms(): Boolean =
        Build.VERSION.SDK_INT < 31 || systemService<AlarmManager>().canScheduleExactAlarms()

    private fun openExactAlarmSettings() {
        if (canScheduleExactAlarms()) {
            toast("Already allowed ✓")
            return
        }
        if (Build.VERSION.SDK_INT >= 31 &&
            !tryStart(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")))
        ) {
            openAppDetails()
        }
    }

    private fun openXiaomiAutostart() {
        val candidates = listOf(
            Intent().setComponent(
                ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")
            ),
            Intent("miui.intent.action.OP_AUTO_START").addCategory(Intent.CATEGORY_DEFAULT),
        )
        if (candidates.none { tryStart(it) }) {
            toast("Couldn't open Autostart directly. On the App info screen, look for “Autostart”.")
            openAppDetails()
        }
    }

    private fun openAppDetails() {
        tryStart(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
    }

    /** This app's notification settings, listing each kind of notification it sends. */
    private fun openNotificationSettings() {
        if (!tryStart(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))) {
            openAppDetails()
        }
    }

    private fun openXiaomiAppBattery() {
        val intent = Intent()
            .setComponent(ComponentName("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"))
            .putExtra("package_name", packageName)
            .putExtra("package_label", getString(R.string.app_name))
        if (!tryStart(intent)) openAppDetails()
    }

    private fun openBatterySettings() {
        if (!tryStart(Intent(Intent.ACTION_POWER_USAGE_SUMMARY))) {
            tryStart(Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS))
        }
    }

    private fun openDataSettings() {
        val intent = Intent(Settings.ACTION_IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS, Uri.parse("package:$packageName"))
        if (!tryStart(intent)) openAppDetails()
    }

    private fun openSoundSettings() {
        tryStart(Intent(Settings.ACTION_SOUND_SETTINGS))
    }

    private fun tryStart(intent: Intent): Boolean = try {
        startActivity(intent)
        true
    } catch (e: Exception) {
        false
    }

    private companion object {
        const val REQUEST_NOTIFICATIONS = 1
        const val REQUEST_LOCAL_NETWORK = 2
    }
}
