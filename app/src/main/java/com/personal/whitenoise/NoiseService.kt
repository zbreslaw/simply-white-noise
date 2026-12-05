package com.personal.whitenoise

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log

/**
 * Foreground service: optionally turns Bluetooth on, plays generated noise, and when
 * stopped (timer, button, or headset loss) fades out, stops, and turns Bluetooth off.
 */
class NoiseService : Service() {

    companion object {
        private const val TAG = "WhiteNoise"

        const val ACTION_START = "com.personal.whitenoise.START"
        const val ACTION_STOP = "com.personal.whitenoise.STOP"
        const val EXTRA_TIMED = "timed"
        const val EXTRA_COLOR = "color"

        // ---- Tuning knobs ----
        const val TIMER_MS = 8L * 60 * 60 * 1000          // 8 hours
        private const val SAMPLE_RATE = 48_000
        private const val FADE_IN_MS = 3_000L
        private const val FADE_OUT_MS = 8_000L
        private const val BT_WAIT_MS = 15_000L             // wait for mask to connect
        private const val BT_OFF_DELAY_MS = 750L           // after audio stops, before BT off
        private const val MASTER_GAIN = 0.6f               // overall loudness ceiling

        private const val CHANNEL_ID = "playback"
        private const val NOTIF_ID = 1
    }

    private val main = Handler(Looper.getMainLooper())
    private var worker: Thread? = null
    @Volatile private var stopRequested = false
    @Volatile private var stopReason = "Stopped"
    private var wakeLock: PowerManager.WakeLock? = null
    private var noisyRegistered = false

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                // Mask disconnected (or died). Stop rather than blast the phone speaker.
                requestStop("Audio device disconnected")
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val timed = intent.getBooleanExtra(EXTRA_TIMED, true)
                val color = runCatching {
                    NoiseColor.valueOf(intent.getStringExtra(EXTRA_COLOR) ?: "")
                }.getOrDefault(NoiseColor.PINK)
                start(timed, color)
            }
            ACTION_STOP -> requestStop("Stopped")
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun start(timed: Boolean, color: NoiseColor) {
        if (worker != null) return // already running

        stopRequested = false
        val endAtElapsed = if (timed) SystemClock.elapsedRealtime() + TIMER_MS else Long.MAX_VALUE
        val endAtWall = if (timed) System.currentTimeMillis() + TIMER_MS else 0L

        startForeground(
            NOTIF_ID,
            buildNotification("Starting…", endAtWall),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        )

        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WhiteNoise:play").apply {
            setReferenceCounted(false)
            acquire(if (timed) TIMER_MS + 15 * 60_000 else 14L * 60 * 60_000)
        }

        registerReceiver(noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        noisyRegistered = true

        NoiseState.update(running = true, status = "Starting…", endAtWall = endAtWall)

        worker = Thread({ runSession(color, endAtElapsed, endAtWall) }, "noise-worker").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    fun requestStop(reason: String) {
        if (worker == null) {
            stopSelf()
            return
        }
        stopReason = reason
        stopRequested = true
    }

    // ---------------- Worker thread ----------------

    private fun runSession(color: NoiseColor, endAtElapsed: Long, endAtWall: Long) {
        val btNote = ensureBluetoothOnAndWait()
        if (stopRequested) {
            finish(alsoBluetoothOff = true)
            return
        }

        val playingStatus = buildString {
            append("Playing ${color.label.lowercase()} noise")
            if (btNote != null) append(" — $btNote")
        }
        NoiseState.update(running = true, status = playingStatus, endAtWall = endAtWall)
        notify(buildNotification(playingStatus, endAtWall))

        var timerFired = false
        try {
            playUntilStopped(color, endAtElapsed) { timerFired = true }
        } catch (t: Throwable) {
            Log.e(TAG, "Playback failed", t)
            stopReason = "Playback error: ${t.message}"
        }
        if (timerFired) stopReason = "Timer finished"
        finish(alsoBluetoothOff = true)
    }

    private fun playUntilStopped(color: NoiseColor, endAtElapsed: Long, onTimer: () -> Unit) {
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT
        )
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf * 4, SAMPLE_RATE * 2 * 4 / 4)) // >= ~250 ms
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        val left = NoiseGenerator(color, System.nanoTime())
        val right = NoiseGenerator(color, System.nanoTime() xor 0x5DEECE66DL)

        val frames = SAMPLE_RATE / 20 // 50 ms chunks
        val buf = FloatArray(frames * 2)

        val fadeInFrames = (SAMPLE_RATE * FADE_IN_MS / 1000).toInt()
        val fadeOutFrames = (SAMPLE_RATE * FADE_OUT_MS / 1000).toInt()
        var framesPlayed = 0L
        var fadeOutLeft = -1 // -1 = not fading out

        track.play()
        try {
            while (true) {
                if (fadeOutLeft < 0) {
                    if (stopRequested) {
                        fadeOutLeft = fadeOutFrames
                    } else if (SystemClock.elapsedRealtime() >= endAtElapsed) {
                        onTimer()
                        fadeOutLeft = fadeOutFrames
                    }
                }

                for (i in 0 until frames) {
                    var g = MASTER_GAIN
                    if (framesPlayed < fadeInFrames) g *= framesPlayed.toFloat() / fadeInFrames
                    if (fadeOutLeft >= 0) {
                        g *= fadeOutLeft.toFloat() / fadeOutFrames
                        if (fadeOutLeft > 0) fadeOutLeft--
                    }
                    buf[2 * i] = left.next() * g
                    buf[2 * i + 1] = right.next() * g
                    framesPlayed++
                }
                track.write(buf, 0, buf.size, AudioTrack.WRITE_BLOCKING)

                if (fadeOutLeft == 0) break
            }
            // Let the tail of the buffer (now silence) drain before stopping.
            buf.fill(0f)
            repeat(6) { track.write(buf, 0, buf.size, AudioTrack.WRITE_BLOCKING) }
        } finally {
            runCatching { track.stop() }
            track.release()
        }
    }

    /** Returns a short note for the status line if something about Bluetooth is off. */
    @SuppressLint("MissingPermission")
    private fun ensureBluetoothOnAndWait(): String? {
        if (!hasBtPermission()) return "no Bluetooth permission"
        val adapter = bluetoothAdapter() ?: return "no Bluetooth adapter"

        if (!adapter.isEnabled) {
            NoiseState.update(running = true, status = "Turning Bluetooth on…")
            notify(buildNotification("Turning Bluetooth on…", NoiseState.endAtWall))
            @Suppress("DEPRECATION")
            val ok = adapter.enable()
            Log.i(TAG, "BluetoothAdapter.enable() returned $ok")
            if (!ok) return "couldn't turn Bluetooth on (Android blocked it)"
        }

        NoiseState.update(running = true, status = "Waiting for mask to connect…")
        notify(buildNotification("Waiting for mask to connect…", NoiseState.endAtWall))
        val deadline = SystemClock.elapsedRealtime() + BT_WAIT_MS
        while (SystemClock.elapsedRealtime() < deadline && !stopRequested) {
            if (bluetoothAudioConnected()) return null
            SystemClock.sleep(250)
        }
        return if (bluetoothAudioConnected()) null else "no Bluetooth audio device, playing on phone"
    }

    private fun bluetoothAudioConnected(): Boolean {
        val am = getSystemService(AudioManager::class.java)
        return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
        }
    }

    @SuppressLint("MissingPermission")
    private fun turnBluetoothOff(): String {
        if (!hasBtPermission()) return "Bluetooth left on (no permission)"
        val adapter = bluetoothAdapter() ?: return "Bluetooth left on (no adapter)"
        if (!adapter.isEnabled) return "Bluetooth already off"
        @Suppress("DEPRECATION")
        val ok = adapter.disable()
        Log.i(TAG, "BluetoothAdapter.disable() returned $ok")
        return if (ok) "Bluetooth turned off" else "Bluetooth left on (Android blocked it)"
    }

    /** Runs on the worker thread after audio has fully stopped. */
    private fun finish(alsoBluetoothOff: Boolean) {
        var btResult = ""
        if (alsoBluetoothOff) {
            SystemClock.sleep(BT_OFF_DELAY_MS)
            btResult = turnBluetoothOff()
        }
        val finalStatus = if (btResult.isEmpty()) stopReason else "$stopReason. $btResult"
        main.post { tearDown(finalStatus) }
    }

    private fun tearDown(finalStatus: String) {
        if (noisyRegistered) {
            runCatching { unregisterReceiver(noisyReceiver) }
            noisyRegistered = false
        }
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        worker = null
        NoiseState.update(running = false, status = finalStatus, endAtWall = 0L)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        // If the system kills us mid-play, make sure the worker exits.
        stopRequested = true
        if (noisyRegistered) runCatching { unregisterReceiver(noisyReceiver) }
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    // ---------------- Helpers ----------------

    private fun hasBtPermission() =
        checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun bluetoothAdapter(): BluetoothAdapter? =
        getSystemService(BluetoothManager::class.java)?.adapter

    private fun notify(n: Notification) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, n)
    }

    private fun buildNotification(text: String, endAtWall: Long): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Playback", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, NoiseService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_noise)
            .setContentTitle("White Noise")
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .apply {
                if (endAtWall > 0) {
                    setWhen(endAtWall)
                    setShowWhen(true)
                    setUsesChronometer(true)
                    setChronometerCountDown(true)
                }
            }
            .build()
    }
}

/** Tiny shared state so the screen can show what the service is doing. */
object NoiseState {
    @Volatile var running = false; private set
    @Volatile var status = "Idle"; private set
    @Volatile var endAtWall = 0L; private set

    var listener: (() -> Unit)? = null
    private val main = Handler(Looper.getMainLooper())

    fun update(running: Boolean, status: String, endAtWall: Long = this.endAtWall) {
        this.running = running
        this.status = status
        this.endAtWall = endAtWall
        main.post { listener?.invoke() }
    }
}
