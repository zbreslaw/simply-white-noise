package com.personal.whitenoise

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView

class MainActivity : Activity() {

    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private val ticker = Handler(Looper.getMainLooper())

    private lateinit var modeGroup: RadioGroup
    private lateinit var colorGroup: RadioGroup
    private lateinit var startStop: Button
    private lateinit var statusText: TextView
    private lateinit var countdownText: TextView

    private val modeTimedId = 1001
    private val modeManualId = 1002

    private var pendingStartAfterPermission = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        volumeControlStream = AudioManager.STREAM_MUSIC
        setContentView(buildUi())
    }

    override fun onResume() {
        super.onResume()
        NoiseState.listener = { refresh() }
        refresh()
        tick()
    }

    override fun onPause() {
        NoiseState.listener = null
        ticker.removeCallbacksAndMessages(null)
        super.onPause()
    }

    // ---------------- UI ----------------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun label(text: String, size: Float, color: Int = Color.LTGRAY) =
        TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(color)
        }

    private fun buildUi(): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(dp(24), dp(48), dp(24), dp(24))
        }

        root.addView(label("White Noise", 28f, Color.WHITE))

        root.addView(label("When to stop", 14f).apply { setPadding(0, dp(28), 0, dp(4)) })
        modeGroup = RadioGroup(this).apply {
            addView(radio(modeTimedId, "After ${NoiseService.TIMER_MS / 3_600_000} hours"))
            addView(radio(modeManualId, "When I press Stop"))
            check(if (prefs.getBoolean("timed", true)) modeTimedId else modeManualId)
            setOnCheckedChangeListener { _, id ->
                prefs.edit().putBoolean("timed", id == modeTimedId).apply()
            }
        }
        root.addView(modeGroup)

        root.addView(label("Sound", 14f).apply { setPadding(0, dp(20), 0, dp(4)) })
        val savedColor = prefs.getString("color", NoiseColor.PINK.name)
        colorGroup = RadioGroup(this).apply {
            NoiseColor.entries.forEachIndexed { i, c -> addView(radio(2000 + i, c.label)) }
            check(2000 + (NoiseColor.entries.indexOfFirst { it.name == savedColor }.coerceAtLeast(0)))
            setOnCheckedChangeListener { _, id ->
                prefs.edit().putString("color", NoiseColor.entries[id - 2000].name).apply()
            }
        }
        root.addView(colorGroup)

        startStop = Button(this).apply {
            textSize = 22f
            setOnClickListener { onStartStop() }
        }
        root.addView(startStop, LinearLayout.LayoutParams(MATCH_PARENT, dp(72)).apply {
            topMargin = dp(32)
        })

        countdownText = label("", 40f, Color.WHITE).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(24), 0, 0)
        }
        root.addView(countdownText, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        statusText = label("", 15f).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
        }
        root.addView(statusText, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        root.addView(label("Use the volume buttons to set loudness.", 13f, Color.GRAY).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(32), 0, 0)
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        return root
    }

    private fun radio(id: Int, text: String) = RadioButton(this).apply {
        this.id = id
        this.text = text
        textSize = 18f
        setTextColor(Color.WHITE)
    }

    private fun refresh() {
        val running = NoiseState.running
        startStop.text = if (running) "Stop" else "Start"
        modeGroup.isEnabled = !running
        for (i in 0 until modeGroup.childCount) modeGroup.getChildAt(i).isEnabled = !running
        for (i in 0 until colorGroup.childCount) colorGroup.getChildAt(i).isEnabled = !running
        statusText.text = NoiseState.status
        updateCountdown()
    }

    private fun tick() {
        updateCountdown()
        ticker.postDelayed({ tick() }, 1000)
    }

    private fun updateCountdown() {
        val end = NoiseState.endAtWall
        countdownText.text = if (NoiseState.running && end > 0) {
            val s = ((end - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
            "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60)
        } else if (NoiseState.running) {
            "∞"
        } else ""
    }

    // ---------------- Actions ----------------

    private fun onStartStop() {
        if (NoiseState.running) {
            startService(Intent(this, NoiseService::class.java).setAction(NoiseService.ACTION_STOP))
            return
        }
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            pendingStartAfterPermission = true
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 1)
            return
        }
        startNoise()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (pendingStartAfterPermission) {
            pendingStartAfterPermission = false
            startNoise() // starts either way; status will say if Bluetooth couldn't be controlled
        }
    }

    private fun startNoise() {
        val timed = modeGroup.checkedRadioButtonId == modeTimedId
        val color = NoiseColor.entries[colorGroup.checkedRadioButtonId - 2000]
        startForegroundService(
            Intent(this, NoiseService::class.java)
                .setAction(NoiseService.ACTION_START)
                .putExtra(NoiseService.EXTRA_TIMED, timed)
                .putExtra(NoiseService.EXTRA_COLOR, color.name)
        )
    }
}
