package com.phuockhanhle.whispervi

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.SystemClock
import com.phuockhanhle.whispervi.core.SAMPLE_RATE
import kotlin.concurrent.thread
import kotlin.math.max

/**
 * Reads 16 kHz mono PCM in 100 ms frames on its own thread. [onAudio] runs on that
 * thread and must be quick, or audio will be lost. The buffer is reused.
 */
class MicCapture(
    private val onAudio: (ShortArray, Int) -> Unit,
    private val onSnapshot: (CaptureSnapshot) -> Unit,
    private val onFailure: (String) -> Unit,
) {
    @Volatile private var running = false
    @Volatile private var muted = false

    private var worker: Thread? = null

    fun start() {
        running = true
        worker = thread(name = "mic-capture") { run() }
    }

    /** Returns once the last audio has been delivered. */
    fun stopAndWait() {
        running = false
        worker?.join()
    }

    private fun run() {
        val stats = CaptureStats(SystemClock.elapsedRealtime())
        val frame = ShortArray(SAMPLE_RATE / 10)
        var failures = 0
        while (running) {
            val record = open()
            if (record != null) {
                try {
                    while (running) {
                        val count = record.read(frame, 0, frame.size)
                        if (count <= 0) break
                        failures = 0
                        onAudio(frame, count)
                        onSnapshot(stats.onAudio(frame, count, SystemClock.elapsedRealtime(), muted))
                    }
                } finally {
                    record.release()
                }
            }
            if (!running) return
            if (++failures > MAX_FAILURES) {
                running = false
                onFailure("The microphone is unavailable. Another app may be using it.")
                return
            }
            stats.onRestart()
            SystemClock.sleep(RETRY_DELAY_MS)
        }
    }

    // The service only starts capture after RECORD_AUDIO has been granted.
    @SuppressLint("MissingPermission")
    private fun open(): AudioRecord? {
        val channel = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, channel, encoding)
        if (minimum <= 0) return null
        val twoSeconds = SAMPLE_RATE * Short.SIZE_BYTES * 2
        var record: AudioRecord? = null
        return try {
            record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE, channel, encoding, max(minimum, twoSeconds),
            )
            check(record.state == AudioRecord.STATE_INITIALIZED)
            watchForMuting(record)
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            record
        } catch (_: RuntimeException) {
            record?.release()
            null
        }
    }

    /** Android sends silence, not an error, when a call or another app takes the mic. */
    private fun watchForMuting(record: AudioRecord) {
        muted = false
        val session = record.audioSessionId
        record.registerAudioRecordingCallback(
            { it.run() },
            object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
                    configs.firstOrNull { it.clientAudioSessionId == session }
                        ?.let { muted = it.isClientSilenced }
                }
            },
        )
    }

    private companion object {
        const val MAX_FAILURES = 10
        const val RETRY_DELAY_MS = 500L
    }
}
