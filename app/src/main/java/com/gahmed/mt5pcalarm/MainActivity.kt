package com.gahmed.mt5pcalarm

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var headerRouteView: TextView
    private lateinit var setupDotView: View
    private lateinit var stopAlarmButton: View
    private lateinit var statusCard: LinearLayout
    private lateinit var statusIconView: ImageView
    private lateinit var statusView: TextView
    private lateinit var routePillView: TextView
    private lateinit var checksView: LinearLayout
    private lateinit var hintsBoxView: LinearLayout
    private lateinit var hintsView: TextView
    private lateinit var alarmSubView: TextView
    private lateinit var historyView: LinearLayout
    private lateinit var historyEmptyCard: View
    private lateinit var historyCountView: TextView
    private lateinit var clearHistoryButton: View

    private val handler = Handler(Looper.getMainLooper())

    /** "5 minutes ago" moves on, and quiet hours come and go. */
    private val refresher = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 15_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        findViewById<View>(R.id.root).padForSystemBars()
        prefs = Prefs(this)

        headerRouteView = findViewById(R.id.tvHeaderRoute)
        setupDotView = findViewById(R.id.vSetupDot)
        stopAlarmButton = findViewById(R.id.btnStopAlarm)
        statusCard = findViewById(R.id.cardStatus)
        statusIconView = findViewById(R.id.ivStatusIcon)
        statusView = findViewById(R.id.tvStatus)
        routePillView = findViewById(R.id.tvRoutePill)
        checksView = findViewById(R.id.llChecks)
        hintsBoxView = findViewById(R.id.llHintsBox)
        hintsView = findViewById(R.id.tvHints)
        alarmSubView = findViewById(R.id.tvAlarmSub)
        historyView = findViewById(R.id.history)
        historyEmptyCard = findViewById(R.id.cardHistoryEmpty)
        historyCountView = findViewById(R.id.tvHistoryCount)
        clearHistoryButton = findViewById(R.id.btnClearHistory)

        stopAlarmButton.setOnClickListener { Ringer.stop(this) }
        findViewById<Switch>(R.id.swAlarms).apply {
            isChecked = prefs.alarmsEnabled
            setOnCheckedChangeListener { _, checked ->
                prefs.alarmsEnabled = checked
                if (!checked) Ringer.stop(this@MainActivity)
                Events.changed()
            }
        }
        findViewById<Button>(R.id.btnTestAlarm).setOnClickListener { ringTestAlarm() }
        clearHistoryButton.setOnClickListener {
            History.clear(this)
            render()
        }
        findViewById<ImageButton>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        val openSetup: (View) -> Unit = { startActivity(Intent(this, SetupActivity::class.java)) }
        findViewById<ImageButton>(R.id.btnSetup).setOnClickListener(openSetup)
        findViewById<Button>(R.id.btnFixSetup).setOnClickListener(openSetup)
        findViewById<Button>(R.id.btnDiagnostics).setOnClickListener { copyDiagnostics() }
        findViewById<TextView>(R.id.tvVersion).text = "Version ${BuildConfig.VERSION_NAME}"

        if (!prefs.setupDone && savedInstanceState == null) {
            startActivity(Intent(this, SetupActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        // Opening the app counts as "I've seen it".
        Ringer.stop(this)
        LinkService.start(this)
        Push.start(this, now = true)
        DirectLink.ensure(this)
        Events.onChange = { render() }
        handler.post(refresher)
    }

    override fun onPause() {
        super.onPause()
        Events.onChange = null
        handler.removeCallbacks(refresher)
    }

    private fun render() {
        val report = Health.report(this)
        val (cardBg, iconRes, statusColorRes) = when (report.level) {
            Health.Level.OK -> Triple(R.drawable.bg_card_ok, R.drawable.ic_check_circle, R.color.status_ok)
            Health.Level.WARN -> Triple(R.drawable.bg_card_warn, R.drawable.ic_warning_circle, R.color.status_warn)
            Health.Level.BAD -> Triple(R.drawable.bg_card_bad, R.drawable.ic_error_circle, R.color.status_bad)
        }
        val statusColor = getColor(statusColorRes)
        statusCard.setBackgroundResource(cardBg)
        statusIconView.setImageResource(iconRes)
        statusIconView.setColorFilter(statusColor)
        statusView.text = stripLeadingStatusEmoji(report.title)
        statusView.setTextColor(statusColor)

        val route = routeBadge(report)
        routePillView.text = route
        headerRouteView.text = route

        checksView.removeAllViews()
        for ((index, check) in report.checks.withIndex()) {
            val (checkIcon, checkColorRes) = when (check.level) {
                Health.Level.OK -> R.drawable.ic_check_circle to R.color.status_ok
                Health.Level.WARN -> R.drawable.ic_warning_circle to R.color.status_warn
                Health.Level.BAD -> R.drawable.ic_error_circle to R.color.status_bad
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
                if (index > 0) setPadding(0, dp(7), 0, 0)
            }
            val icon = ImageView(this).apply {
                setImageResource(checkIcon)
                setColorFilter(getColor(checkColorRes))
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply {
                    topMargin = dp(2)
                    marginEnd = dp(8)
                }
            }
            val label = TextView(this).apply {
                text = check.text
                textSize = 14f
                setTextColor(getColor(R.color.text_primary))
                setLineSpacing(dp(2).toFloat(), 1f)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            row.addView(icon)
            row.addView(label)
            checksView.addView(row)
        }

        val hints = report.hints
        setupDotView.visibility = if (hints.isNotEmpty()) View.VISIBLE else View.GONE
        hintsBoxView.visibility = if (hints.isEmpty()) View.GONE else View.VISIBLE
        if (hints.isNotEmpty()) {
            hintsView.text = hints.joinToString("\n") { "• $it" }
        }

        alarmSubView.text = when {
            !prefs.alarmsEnabled -> "Alarms switched off"
            prefs.isQuietNow() -> "Quiet hours until ${Times.ofDay(this, prefs.quietEnd)}"
            else -> "Active 24/7 – rings even on silent"
        }

        LinkService.refresh(this)
        stopAlarmButton.visibility = if (Ringer.isRinging) View.VISIBLE else View.GONE
        renderHistory()
    }

    private fun copyDiagnostics() {
        val report = Health.report(this)
        val text = listOf(
            "MT5 PC Alarm ${BuildConfig.VERSION_NAME} · ${Build.MODEL} · Android ${Build.VERSION.RELEASE} · ${Build.VERSION.INCREMENTAL}",
            report.title,
            report.checks.joinToString("\n") { it.line },
            "Wi-Fi link: " + (DirectLink.peer?.let { "linked to $it" } ?: "not linked") +
                (if (DirectLink.localNetworkAllowed(this)) "" else " (not allowed)"),
            "Firebase: " + when {
                !Push.isConfigured -> "not in this build"
                Prefs(this).pushSubscribed -> "subscribed" + (if (Push.token != null) ", address known" else "")
                else -> "not subscribed yet"
            },
            "Internet: " + when {
                Net.isBlocked(this) -> "blocked for this app by the phone"
                Net.hasInternet(this) -> "yes"
                else -> "none"
            },
            "Hotspot: " + HotspotDetector.read(this).let { "${it.state} (${it.source})" } +
                " · alarm=" + (if (Prefs(this).hotspotAlarmEnabled) "on" else "off"),
            "Wi-Fi drop alarm: " + (if (Prefs(this).wifiDropAlarmEnabled) "on" else "off") +
                " · armed=" + Prefs(this).wifiDropMonitorState.armed +
                " · delay=${Prefs(this).monitorDelaySeconds}s",
            "--- log",
            Diary.text(this),
        ).joinToString("\n")
        systemService<ClipboardManager>().setPrimaryClip(ClipData.newPlainText("MT5 PC Alarm report", text))
        toast("Report copied. Paste it to Claude.")
    }

    private fun renderHistory() {
        val entries = History.entries(this)
        historyView.removeAllViews()
        historyEmptyCard.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
        clearHistoryButton.visibility = if (entries.isEmpty()) View.GONE else View.VISIBLE
        historyCountView.visibility = if (entries.isEmpty()) View.GONE else View.VISIBLE
        if (entries.isNotEmpty()) {
            historyCountView.text = entries.size.toString()
        }

        for (entry in entries.take(SHOWN_ENTRIES)) {
            val accentColor = getColor(
                when (entry.outcome) {
                    Outcome.RANG -> R.color.status_ok
                    Outcome.LATE, Outcome.QUIET -> R.color.status_warn
                    Outcome.TOO_OLD, Outcome.OFF, Outcome.MUTED, Outcome.WITH_OTHERS -> R.color.text_muted
                }
            )

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setBackgroundResource(R.drawable.bg_card)
                setPadding(dp(12), dp(12), dp(14), dp(12))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    bottomMargin = dp(10)
                }
            }

            val bar = View(this).apply {
                setBackgroundResource(R.drawable.bg_accent_bar)
                backgroundTintList = ColorStateList.valueOf(accentColor)
                layoutParams = LinearLayout.LayoutParams(dp(4), LinearLayout.LayoutParams.MATCH_PARENT).apply {
                    marginEnd = dp(12)
                }
            }

            val content = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val terminalChip = TextView(this).apply {
                text = when {
                    entry.test -> "Test"
                    entry.terminal.isNotEmpty() -> entry.terminal
                    else -> "MT5"
                }
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(getColor(R.color.text_secondary))
                setBackgroundResource(R.drawable.bg_chip)
                setPadding(dp(8), dp(3), dp(8), dp(3))
            }
            topRow.addView(terminalChip)

            if (entry.more > 0) {
                val moreChip = TextView(this).apply {
                    text = "+${entry.more} more"
                    textSize = 11f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(getColor(R.color.status_warn))
                    setBackgroundResource(R.drawable.bg_chip_warn)
                    setPadding(dp(8), dp(3), dp(8), dp(3))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        marginStart = dp(6)
                    }
                }
                topRow.addView(moreChip)
            }

            val timeView = TextView(this).apply {
                text = Times.stamp(this@MainActivity, entry.time)
                textSize = 12f
                setTextColor(getColor(R.color.text_muted))
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(8)
                }
            }
            topRow.addView(timeView)
            content.addView(topRow)

            if (entry.source.isNotEmpty()) {
                val cleanSource = if (" (" in entry.source) {
                    entry.source.replace(" (", " · ").removeSuffix(")")
                } else {
                    entry.source
                }
                content.addView(TextView(this).apply {
                    text = cleanSource
                    textSize = 13f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(getColor(R.color.text_secondary))
                    setPadding(0, dp(6), 0, 0)
                })
            }

            if (entry.text.isNotEmpty()) {
                content.addView(TextView(this).apply {
                    text = entry.text
                    textSize = 15f
                    setTextColor(getColor(R.color.text_primary))
                    setLineSpacing(dp(2).toFloat(), 1f)
                    setPadding(0, dp(4), 0, 0)
                })
            }

            val outcomeRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, 0)
            }
            val dot = View(this).apply {
                setBackgroundResource(R.drawable.bg_dot)
                backgroundTintList = ColorStateList.valueOf(accentColor)
                layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply {
                    marginEnd = dp(6)
                }
            }
            val outcomeLabel = TextView(this).apply {
                text = stripLeadingStatusEmoji(entry.outcome.label)
                textSize = 12f
                setTextColor(getColor(R.color.text_secondary))
            }
            outcomeRow.addView(dot)
            outcomeRow.addView(outcomeLabel)
            content.addView(outcomeRow)

            card.addView(bar)
            card.addView(content)
            historyView.addView(card)
        }
    }

    private companion object {
        const val SHOWN_ENTRIES = 40
    }
}
