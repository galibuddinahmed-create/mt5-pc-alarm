package com.gahmed.mt5pcalarm

import android.app.Activity
import android.app.TimePickerDialog
import android.content.Intent
import android.os.Bundle
import android.text.format.DateFormat
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView

class SettingsActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var quietStartButton: Button
    private lateinit var quietEndButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        findViewById<View>(R.id.root).padForSystemBars()
        prefs = Prefs(this)

        renderTerminals()

        setUpSpinner(
            findViewById(R.id.spRingTime),
            Prefs.RING_SECONDS.map { "Ring for up to ${ringTime(it)}" },
            Prefs.RING_SECONDS.indexOf(prefs.ringSeconds).coerceAtLeast(0),
        ) { position ->
            prefs.ringSeconds = Prefs.RING_SECONDS[position]
        }
        findViewById<Switch>(R.id.swVibrate).apply {
            isChecked = prefs.vibrate
            setOnCheckedChangeListener { _, checked -> prefs.vibrate = checked }
        }
        findViewById<Button>(R.id.btnTestAlarm).setOnClickListener { ringTestAlarm() }

        val quietSwitch = findViewById<Switch>(R.id.swQuiet)
        quietStartButton = findViewById(R.id.btnQuietStart)
        quietEndButton = findViewById(R.id.btnQuietEnd)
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

        findViewById<Button>(R.id.btnSetup).setOnClickListener {
            startActivity(Intent(this, SetupActivity::class.java))
        }
    }

    /** One switch per MT5 the PC has told us about. */
    private fun renderTerminals() {
        val column = findViewById<LinearLayout>(R.id.terminals)
        column.removeAllViews()
        val names = prefs.knownTerminals
        if (names.isEmpty()) {
            column.addView(TextView(this).apply {
                text = getString(R.string.terminals_empty)
                textSize = 15f
            })
            return
        }
        for (name in names) {
            column.addView(Switch(this).apply {
                text = "Ring for $name"
                textSize = 16f
                minHeight = dp(48)
                isChecked = !prefs.isMuted(name)
                setOnCheckedChangeListener { _, checked -> prefs.setMuted(name, !checked) }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun ringTime(seconds: Int): String = when {
        seconds < 60 -> "$seconds seconds"
        seconds == 60 -> "1 minute"
        else -> "${seconds / 60} minutes"
    }

    /** Calls [onChange] only when the user picks something different. */
    private fun setUpSpinner(spinner: Spinner, labels: List<String>, selected: Int, onChange: (Int) -> Unit) {
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spinner.setSelection(selected)
        var current = selected
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (position == current) return
                current = position
                onChange(position)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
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

    private fun renderQuietHours() {
        val enabled = prefs.quietEnabled
        quietStartButton.text = "From ${Times.ofDay(this, prefs.quietStart)}"
        quietEndButton.text = "Until ${Times.ofDay(this, prefs.quietEnd)}"
        quietStartButton.isEnabled = enabled
        quietEndButton.isEnabled = enabled
    }
}
