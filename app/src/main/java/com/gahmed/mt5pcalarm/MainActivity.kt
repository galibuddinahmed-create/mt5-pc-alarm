package com.gahmed.mt5pcalarm

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var statusView: TextView
    private lateinit var checksView: TextView
    private lateinit var hintsView: TextView
    private lateinit var stopAlarmButton: Button
    private lateinit var historyView: LinearLayout
    private lateinit var historyEmptyView: TextView
    private lateinit var clearHistoryButton: Button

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

        statusView = findViewById(R.id.tvStatus)
        checksView = findViewById(R.id.tvChecks)
        hintsView = findViewById(R.id.tvHints)
        stopAlarmButton = findViewById(R.id.btnStopAlarm)
        historyView = findViewById(R.id.history)
        historyEmptyView = findViewById(R.id.tvHistoryEmpty)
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
        findViewById<Button>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        findViewById<Button>(R.id.btnSetup).setOnClickListener {
            startActivity(Intent(this, SetupActivity::class.java))
        }

        findViewById<Button>(R.id.btnDiagnostics).setOnClickListener { copyDiagnostics() }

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
        statusView.text = report.title
        statusView.setTextColor(
            getColor(
                when (report.level) {
                    Health.Level.OK -> R.color.status_ok
                    Health.Level.WARN -> R.color.status_warn
                    Health.Level.BAD -> R.color.problem
                }
            )
        )
        checksView.text = report.checks.joinToString("\n") { it.line }
        val hints = report.hints
        hintsView.text = hints.joinToString("\n") { "→ $it" }
        hintsView.visibility = if (hints.isEmpty()) View.GONE else View.VISIBLE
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
            "--- log",
            Diary.text(this),
        ).joinToString("\n")
        systemService<ClipboardManager>().setPrimaryClip(ClipData.newPlainText("MT5 PC Alarm report", text))
        toast("Report copied. Paste it to Claude.")
    }

    private fun renderHistory() {
        val entries = History.entries(this)
        historyView.removeAllViews()
        historyEmptyView.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
        clearHistoryButton.visibility = if (entries.isEmpty()) View.GONE else View.VISIBLE
        for (entry in entries.take(SHOWN_ENTRIES)) {
            val header = TextView(this).apply {
                text = listOf(Times.stamp(this@MainActivity, entry.time), entry.terminal, entry.source)
                    .filter { it.isNotEmpty() }
                    .joinToString(" · ")
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
            }
            val body = TextView(this).apply {
                text = entry.text
                textSize = 15f
                visibility = if (entry.text.isEmpty()) View.GONE else View.VISIBLE
            }
            val outcome = TextView(this).apply {
                text = (if (entry.more > 0) "+${entry.more} more at the same moment, listed above\n" else "") +
                    entry.outcome.label
                textSize = 13f
                alpha = 0.75f
            }
            historyView.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(8), 0, dp(8))
                addView(header)
                addView(body)
                addView(outcome)
            })
        }
    }

    private companion object {
        const val SHOWN_ENTRIES = 40
    }
}
