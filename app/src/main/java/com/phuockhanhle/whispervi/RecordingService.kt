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
import com.phuockhanhle.whispervi.core.Language
import com.phuockhanhle.whispervi.core.Pipeline
import com.phuockhanhle.whispervi.core.PipelineEvent
import com.phuockhanhle.whispervi.core.SessionWriter
import com.phuockhanhle.whispervi.core.TranscriptLine
import com.phuockhanhle.whispervi.core.WavWriter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import kotlin.concurrent.thread

enum class Phase { IDLE, LOADING, LISTENING, FINISHING }

data class RecordingState(
    val phase: Phase = Phase.IDLE,
    val capture: CaptureSnapshot = CaptureSnapshot(),
    val lines: List<TranscriptLine> = emptyList(),
    val partial: String = "",
    val latenciesMs: List<Long> = emptyList(),
    val backlogMs: Long = 0,
    val droppedMs: Long = 0,
    val peakMemoryMb: Int = 0,
    val error: String? = null,
) {
    val active get() = phase != Phase.IDLE
}

/**
 * Listens, transcribes, translates and saves while the screen is locked or another
 * app is open. All state changes happen on the main thread.
 */
class RecordingService : Service() {
    private inner class Recording(val language: Language, val keepAudio: Boolean) {
        val writer: SessionWriter = sessions(this@RecordingService).create(language, System.currentTimeMillis())
        val wav: WavWriter? = if (keepAudio) writer.openAudio() else null
        @Volatile var wavFailed = false
        lateinit var pipeline: Pipeline
        lateinit var mic: MicCapture

        fun onAudio(buffer: ShortArray, count: Int) {
            pipeline.offer(FloatArray(count) { buffer[it] / 32768f })
            if (wav != null && !wavFailed) {
                try {
                    wav.write(buffer, count)
                } catch (_: IOException) {
                    wavFailed = true
                    main.post { warn("Audio could not be saved. Your storage may be full.") }
                }
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var recording: Recording? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var shownText = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> if (recording == null) begin()
            ACTION_STOP -> finish()
            else -> if (recording == null) stopSelf()
        }
        // Android forbids restarting the mic from the background, so don't ask it to.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // Normally finish() has already run. This covers Android ending the service early.
        recording?.let { r ->
            recording = null
            thread {
                r.mic.stopAndWait()
                r.pipeline.cancel()
                runCatching { r.wav?.close() }
                runCatching { r.writer.close() }
            }
        }
        wakeLock?.takeIf { it.isHeld }?.release()
        mutableState.value = mutableState.value.copy(phase = Phase.IDLE, partial = "")
        super.onDestroy()
    }

    private fun begin() {
        createChannel()
        mutableState.value = RecordingState(phase = Phase.LOADING)
        shownText = R.string.notification_loading
        try {
            startForeground(
                NOTIFICATION_ID, notification(shownText), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } catch (e: RuntimeException) {
            fail("Android refused to start background recording: ${e.message}")
            return
        }
        acquireWakeLock()

        val settings = Settings(this)
        val current = try {
            Recording(settings.language, settings.keepAudio)
        } catch (e: IOException) {
            fail("Could not create the recording: ${e.message}")
            return
        }
        val models = models(this)
        current.pipeline = Pipeline(
            load = {
                loadEngines(models, current.language).also {
                    main.post { if (mutableState.value.phase == Phase.LOADING) update { copy(phase = Phase.LISTENING) } }
                }
            },
            partials = true,
        ) { event ->
            save(current, event)
            main.post { show(event) }
        }
        current.mic = MicCapture(
            onAudio = current::onAudio,
            onSnapshot = { snapshot -> main.post { if (recording === current) show(current, snapshot) } },
            onFailure = { message -> main.post { if (recording === current) { warn(message); finish() } } },
        )
        recording = current
        current.mic.start()
    }

    /** Stops the mic at once, then finishes the speech already recorded. */
    private fun finish() {
        val current = recording ?: return
        if (mutableState.value.phase == Phase.FINISHING) return
        update { copy(phase = Phase.FINISHING) }
        thread(name = "finish") {
            current.mic.stopAndWait()
            runCatching { current.wav?.close() }
            current.pipeline.finish()
            runCatching { current.writer.close() }
            main.post {
                recording = null
                stopSelf()
            }
        }
    }

    private fun save(current: Recording, event: PipelineEvent) {
        try {
            when (event) {
                is PipelineEvent.Transcribed -> current.writer.transcribed(event)
                is PipelineEvent.Translated -> current.writer.translated(event)
                else -> Unit
            }
        } catch (_: IOException) {
            main.post { warn("The transcript could not be saved. Your storage may be full.") }
        }
    }

    private fun show(event: PipelineEvent) {
        when (event) {
            is PipelineEvent.Partial -> update { copy(partial = event.text) }
            is PipelineEvent.Transcribed -> update {
                copy(lines = lines + TranscriptLine(event.id, event.startMs, event.endMs, event.text), partial = "")
            }
            is PipelineEvent.Translated -> update {
                copy(
                    lines = lines.map { if (it.id == event.id) it.copy(translation = event.text) else it },
                    latenciesMs = latenciesMs + event.latencyMs,
                )
            }
            is PipelineEvent.Failed -> {
                warn("Transcription stopped: ${event.message}")
                finish()
            }
        }
    }

    private fun show(current: Recording, snapshot: CaptureSnapshot) {
        val state = mutableState.value
        val memory = if (snapshot.audioMs / 5000 != state.capture.audioMs / 5000) {
            maxOf(state.peakMemoryMb, residentMemoryMb())
        } else {
            state.peakMemoryMb
        }
        update {
            copy(
                capture = snapshot, backlogMs = current.pipeline.backlogMs,
                droppedMs = current.pipeline.droppedMs, peakMemoryMb = memory,
            )
        }
        val text = when {
            snapshot.muted -> R.string.notification_silenced
            mutableState.value.phase == Phase.LOADING -> R.string.notification_loading
            else -> R.string.notification_text
        }
        if (text != shownText) {
            shownText = text
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text))
        }
    }

    private fun warn(message: String) = update { copy(error = message) }

    private fun fail(message: String) {
        warn(message)
        stopSelf()
    }

    private inline fun update(change: RecordingState.() -> RecordingState) {
        mutableState.value = mutableState.value.change()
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

    private fun notification(text: Int): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, intent(this, ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        val icon = Icon.createWithResource(this, R.drawable.ic_notification)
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
            context.startService(intent(context, ACTION_START))
        }

        fun stop(context: Context) {
            if (state.value.active) context.startService(intent(context, ACTION_STOP))
        }

        private fun intent(context: Context, action: String) =
            Intent(context, RecordingService::class.java).setAction(action)
    }
}

/** Physical memory used by the whole app, including the native model memory. */
fun residentMemoryMb(): Int = runCatching {
    java.io.File("/proc/self/status").readLines().first { it.startsWith("VmRSS:") }
        .filter { it.isDigit() }.toInt() / 1024
}.getOrDefault(0)
