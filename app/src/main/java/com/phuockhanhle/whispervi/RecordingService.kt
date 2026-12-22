package com.phuockhanhle.whispervi

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class RecordingState(
    val running: Boolean = false,
    val capture: CaptureSnapshot = CaptureSnapshot(),
    val error: String? = null,
)

/** Keeps the microphone running while the screen is locked or another app is open. */
class RecordingService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var capture: MicCapture? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var notifiedMuted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> if (capture == null) begin()
            else -> stopSelf()
        }
        // Android forbids restarting the mic from the background, so don't ask it to.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        capture?.stop()
        capture = null
        wakeLock?.takeIf { it.isHeld }?.release()
        mutableState.value = mutableState.value.copy(running = false)
        super.onDestroy()
    }

    private fun begin() {
        createChannel()
        try {
            startForeground(
                NOTIFICATION_ID,
                notification(muted = false),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } catch (e: RuntimeException) {
            fail("Android refused to start background recording: ${e.message}")
            return
        }
        acquireWakeLock()
        notifiedMuted = false
        mutableState.value = RecordingState(running = true)

        lateinit var session: MicCapture
        session = MicCapture(
            onSnapshot = { main.post { if (capture === session) show(it) } },
            onFailure = { main.post { if (capture === session) fail(it) } },
        )
        capture = session
        session.start()
    }

    private fun show(snapshot: CaptureSnapshot) {
        mutableState.value = RecordingState(running = true, capture = snapshot)
        if (snapshot.muted != notifiedMuted) {
            notifiedMuted = snapshot.muted
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, notification(snapshot.muted))
        }
    }

    private fun fail(message: String) {
        mutableState.value = mutableState.value.copy(running = false, error = message)
        stopSelf()
    }

    // Released in onDestroy. A timeout would silently end long recordings.
    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "whispervi:recording")
            .apply { acquire() }
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW,
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun notification(muted: Boolean): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, intent(this, ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        val icon = Icon.createWithResource(this, R.drawable.ic_notification)
        val text = if (muted) R.string.notification_silenced else R.string.notification_text
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(icon)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(text))
            .setContentIntent(open)
            .setOngoing(true)
            .setUsesChronometer(true)
            .setWhen(System.currentTimeMillis() - mutableState.value.capture.elapsedMs)
            .addAction(Notification.Action.Builder(icon, getString(R.string.stop), stop).build())
            .build()
    }

    companion object {
        private const val ACTION_START = "com.phuockhanhle.whispervi.START"
        private const val ACTION_STOP = "com.phuockhanhle.whispervi.STOP"
        private const val CHANNEL_ID = "listening"
        private const val NOTIFICATION_ID = 1

        private val mutableState = MutableStateFlow(RecordingState())
        val state: StateFlow<RecordingState> = mutableState.asStateFlow()

        /** Call only while the app is on screen and RECORD_AUDIO is granted. */
        fun start(context: Context) {
            mutableState.value = RecordingState()
            context.startService(intent(context, ACTION_START))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, RecordingService::class.java))
        }

        private fun intent(context: Context, action: String) =
            Intent(context, RecordingService::class.java).setAction(action)
    }
}
