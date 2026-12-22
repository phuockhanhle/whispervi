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
import java.io.File
import java.io.IOException

/**
 * Keeps one [Work] running while the screen is locked or another app is open. It owns the
 * notification and the shared state, and knows nothing about audio or models.
 */
class WorkService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var work: Work? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var shownText = 0

    /** Updates are applied in order on the main thread. */
    private val host = object : Work.Host {
        override fun update(change: WorkState.() -> WorkState) {
            main.post {
                mutableState.value = mutableState.value.change()
                refreshNotification()
            }
        }

        override fun done() {
            main.post {
                work = null
                stopSelf()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> if (work == null) pending?.let { begin(it) }
            ACTION_STOP -> work?.stop()
        }
        pending = null
        if (work == null) stopSelf()
        // Android forbids restarting the mic from the background, so don't ask it to.
        return START_NOT_STICKY
    }

    /** Android 15 limits work without a microphone to six hours a day. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        host.update { copy(error = "Android's daily limit for background work was reached.") }
        work?.stop()
        // Android closes the app unless this happens within a few seconds.
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        work?.stop() // Only set if Android ends the service early.
        work = null
        wakeLock?.takeIf { it.isHeld }?.release()
        mutableState.value = mutableState.value.copy(phase = Phase.IDLE, partial = "", progress = null)
        super.onDestroy()
    }

    private fun begin(request: Request) {
        createChannel()
        mutableState.value = WorkState(request = request, phase = Phase.LOADING)
        shownText = notificationText()
        val type = if (request is Request.Listen) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        }
        try {
            startForeground(NOTIFICATION_ID, notification(), type)
            work = when (request) {
                is Request.SelfTest -> SelfTestWork(this, request.durationMs, host)
                else -> TranscriptionWork(this, request, host)
            }
        } catch (e: RuntimeException) {
            fail("Android refused to start: ${e.message}")
            return
        } catch (e: IOException) {
            fail("Could not create the recording: ${e.message}")
            return
        }
        acquireWakeLock()
        work?.start()
    }

    private fun fail(message: String) {
        mutableState.value = mutableState.value.copy(error = message)
    }

    // Released in onDestroy. A timeout would silently end long recordings.
    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "whispervi:work")
            .apply { acquire() }
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW,
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun refreshNotification() {
        val text = notificationText()
        if (text == shownText || work == null) return
        shownText = text
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
    }

    private fun notificationText(): Int {
        val state = mutableState.value
        return when {
            state.request !is Request.Listen -> R.string.notification_offline
            state.capture.muted -> R.string.notification_silenced
            state.phase == Phase.LOADING -> R.string.notification_loading
            else -> R.string.notification_text
        }
    }

    private fun notification(): Notification {
        val title = when (mutableState.value.request) {
            is Request.Import -> R.string.notification_import_title
            is Request.SelfTest -> R.string.notification_test_title
            else -> R.string.notification_title
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, intent(this, ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        val icon = Icon.createWithResource(this, R.drawable.ic_notification)
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(icon)
            .setContentTitle(getString(title))
            .setContentText(getString(shownText))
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

        private val mutableState = MutableStateFlow(WorkState())
        val state: StateFlow<WorkState> = mutableState.asStateFlow()

        // The service runs in this process, so the request needs no serialising.
        private var pending: Request? = null

        /** Call on the main thread, while the app is on screen. Listening needs RECORD_AUDIO. */
        fun start(context: Context, request: Request) {
            if (state.value.active) return
            pending = request
            context.startService(intent(context, ACTION_START))
        }

        fun stop(context: Context) {
            if (state.value.active) context.startService(intent(context, ACTION_STOP))
        }

        private fun intent(context: Context, action: String) =
            Intent(context, WorkService::class.java).setAction(action)
    }
}

/** Physical memory used by the whole app, including the native model memory. */
fun residentMemoryMb(): Int = runCatching {
    File("/proc/self/status").useLines { lines ->
        lines.first { it.startsWith("VmRSS:") }.filter { it.isDigit() }.toInt() / 1024
    }
}.getOrDefault(0)
