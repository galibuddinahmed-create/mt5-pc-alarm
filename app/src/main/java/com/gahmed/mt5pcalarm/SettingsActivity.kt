package com.gahmed.mt5pcalarm

import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateFormat
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView

class SettingsActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var ringTimeView: TextView
    private lateinit var quietSubView: TextView
    private lateinit var quietTimesRow: View
    private lateinit var quietStartButton: View
    private lateinit var quietEndButton: View
    private lateinit var quietStartText: TextView
    private lateinit var quietEndText: TextView
    private lateinit var hotspotSubView: TextView
    private lateinit var wifiDropSubView: TextView
    private lateinit var monitorDelayView: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val monitorRefresher = object : Runnable {
        override fun run() {
            renderConnectionMonitors()
            handler.postDelayed(this, 2_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        findViewById<View>(R.id.root).padForSystemBars()
        prefs = Prefs(this)

        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }

        ringTimeView = findViewById(R.id.tvRingTime)
        renderRingTime()
        findViewById<View>(R.id.rowRingTime).setOnClickListener { pickRingTime() }

        findViewById<Switch>(R.id.swVibrate).apply {
            isChecked = prefs.vibrate
            setOnCheckedChangeListener { _, checked -> prefs.vibrate = checked }
        }
        findViewById<Button>(R.id.btnTestAlarm).setOnClickListener { ringTestAlarm() }

        val quietSwitch = findViewById<Switch>(R.id.swQuiet)
        quietSubView = findViewById(R.id.tvQuietSub)
        quietTimesRow = findViewById(R.id.llQuietTimes)
        quietStartButton = findViewById(R.id.btnQuietStart)
        quietEndButton = findViewById(R.id.btnQuietEnd)
        quietStartText = findViewById(R.id.tvQuietStart)
        quietEndText = findViewById(R.id.tvQuietEnd)

        quietSwitch.isChecked = prefs.quietEnabled
        quietSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.quietEnabled = checked
            renderQuietHours()
        }
        quietStartButton.setOnClickListener {
            pickTime(prefs.quietStart) {
                prefs.quietStart = it
                renderQuietHours()
            }
        }
        quietEndButton.setOnClickListener {
            pickTime(prefs.quietEnd) {
                prefs.quietEnd = it
                renderQuietHours()
            }
        }
        renderQuietHours()

        hotspotSubView = findViewById(R.id.tvHotspotSub)
        wifiDropSubView = findViewById(R.id.tvWifiDropSub)
        monitorDelayView = findViewById(R.id.tvMonitorDelay)
        findViewById<Switch>(R.id.swHotspotAlarm).apply {
            isChecked = prefs.hotspotAlarmEnabled
            setOnCheckedChangeListener { _, checked ->
                prefs.hotspotAlarmEnabled = checked
                prefs.hotspotMonitorState = MonitorState()
                ConnectionMonitor.check(this@SettingsActivity)
                renderConnectionMonitors()
            }
        }
        findViewById<Switch>(R.id.swWifiDropAlarm).apply {
            isChecked = prefs.wifiDropAlarmEnabled
            setOnCheckedChangeListener { _, checked ->
                prefs.wifiDropAlarmEnabled = checked
                prefs.wifiDropMonitorState = MonitorState()
                ConnectionMonitor.check(this@SettingsActivity)
                renderConnectionMonitors()
            }
        }
        findViewById<View>(R.id.rowMonitorDelay).setOnClickListener { pickMonitorDelay() }
        renderMonitorDelay()
        renderConnectionMonitors()

        val howBody = findViewById<TextView>(R.id.tvHowItWorks)
        val howChevron = findViewById<ImageView>(R.id.ivHowChevron)
        findViewById<View>(R.id.rowHowItWorks).setOnClickListener {
            val expand = howBody.visibility != View.VISIBLE
            howBody.visibility = if (expand) View.VISIBLE else View.GONE
            howChevron.rotation = if (expand) 180f else 0f
        }

        findViewById<View>(R.id.rowSetup).setOnClickListener {
            startActivity(Intent(this, SetupActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        renderTerminals()
        handler.post(monitorRefresher)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(monitorRefresher)
    }

    /** One switch per MT5 the PC has told us about. */
    private fun renderTerminals() {
        val column = findViewById<LinearLayout>(R.id.terminals)
        column.removeAllViews()
        val names = prefs.knownTerminals
        if (names.isEmpty()) {
            column.addView(TextView(this).apply {
                text = getString(R.string.terminals_empty)
                textSize = 14f
                setTextColor(getColor(R.color.text_secondary))
                setLineSpacing(dp(2).toFloat(), 1f)
            })
            return
        }
        val openMap = prefs.pcTerminals.associate { it.name to it.open }
        names.forEachIndexed { index, name ->
            if (index > 0) {
                column.addView(dividerView().apply {
                    (layoutParams as LinearLayout.LayoutParams).apply {
                        topMargin = dp(8)
                        bottomMargin = dp(8)
                    }
                })
            }
            val isOpen = openMap[name] == true
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48)
            }
            val dot = View(this).apply {
                setBackgroundResource(R.drawable.bg_dot)
                backgroundTintList = ColorStateList.valueOf(
                    getColor(if (isOpen) R.color.status_ok else R.color.text_muted)
                )
                layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                    marginEnd = dp(12)
                }
            }
            val labels = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(12)
                }
            }
            labels.addView(TextView(this).apply {
                text = name
                textSize = 15f
                setTextColor(getColor(R.color.text_primary))
            })
            labels.addView(TextView(this).apply {
                text = if (isOpen) "Open on PC" else "Closed on PC"
                textSize = 12f
                setTextColor(getColor(if (isOpen) R.color.status_ok else R.color.text_muted))
            })
            val toggle = Switch(this).apply {
                minHeight = dp(48)
                isChecked = !prefs.isMuted(name)
                setOnCheckedChangeListener { _, checked -> prefs.setMuted(name, !checked) }
            }
            row.addView(dot)
            row.addView(labels)
            row.addView(toggle)
            column.addView(row)
        }
    }

    private fun renderRingTime() {
        ringTimeView.text = ringTime(prefs.ringSeconds)
    }

    private fun pickRingTime() {
        val options = Prefs.RING_SECONDS.map { ringTime(it) }.toTypedArray()
        val selected = Prefs.RING_SECONDS.indexOf(prefs.ringSeconds).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Stop ringing after")
            .setSingleChoiceItems(options, selected) { dialog, which ->
                prefs.ringSeconds = Prefs.RING_SECONDS[which]
                renderRingTime()
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun ringTime(seconds: Int): String = when {
        seconds < 60 -> "$seconds seconds"
        seconds == 60 -> "1 minute"
        else -> "${seconds / 60} minutes"
    }

    private fun pickTime(current: Int, onPicked: (Int) -> Unit) {
        TimePickerDialog(
            this,
            { _, hour, minute -> onPicked(hour * 60 + minute) },
            current / 60,
            current % 60,
            DateFormat.is24HourFormat(this),
        ).show()
    }

    private fun renderMonitorDelay() {
        monitorDelayView.text = ringTime(prefs.monitorDelaySeconds)
    }

    private fun pickMonitorDelay() {
        val options = Prefs.MONITOR_DELAY_SECONDS.map { ringTime(it) }.toTypedArray()
        val selected = Prefs.MONITOR_DELAY_SECONDS.indexOf(prefs.monitorDelaySeconds).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Alert delay")
            .setSingleChoiceItems(options, selected) { dialog, which ->
                prefs.monitorDelaySeconds = Prefs.MONITOR_DELAY_SECONDS[which]
                renderMonitorDelay()
                renderConnectionMonitors()
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun renderConnectionMonitors() {
        hotspotSubView.text = ConnectionMonitor.hotspotSummary(this)
        wifiDropSubView.text = ConnectionMonitor.wifiDropSummary(this)
    }

    private fun renderQuietHours() {
        val enabled = prefs.quietEnabled
        quietStartText.text = Times.ofDay(this, prefs.quietStart)
        quietEndText.text = Times.ofDay(this, prefs.quietEnd)
        quietSubView.text = if (enabled) {
            "Silent from ${Times.ofDay(this, prefs.quietStart)} to ${Times.ofDay(this, prefs.quietEnd)}"
        } else {
            "Off – rings 24/7"
        }
        quietStartButton.isEnabled = enabled
        quietEndButton.isEnabled = enabled
        quietTimesRow.alpha = if (enabled) 1f else 0.45f
    }
}
