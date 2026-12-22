package com.phuockhanhle.whispervi

import com.phuockhanhle.whispervi.core.SAMPLE_RATE
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

const val SILENCE_DB = -90f

/** What the screen shows. [captureRatio] near 1.0 means no audio was lost. */
data class CaptureSnapshot(
    val levelDb: Float = SILENCE_DB,
    val elapsedMs: Long = 0,
    val audioMs: Long = 0,
    val longestGapMs: Long = 0,
    val mutedMs: Long = 0,
    val restarts: Int = 0,
    val muted: Boolean = false,
) {
    val captureRatio: Float
        get() = if (elapsedMs <= 0) 1f else (audioMs.toFloat() / elapsedMs).coerceAtMost(1f)
}

/**
 * Compares the audio received with real time passed, to prove whether recording
 * survived the screen being locked. Plain Kotlin, so it is unit tested without a phone.
 */
class CaptureStats(private val startMs: Long) {
    private var samples = 0L
    private var lastReadMs = startMs
    private var longestGapMs = 0L
    private var mutedSamples = 0L
    private var restarts = 0

    fun onRestart() {
        restarts++
    }

    fun onAudio(buffer: ShortArray, count: Int, nowMs: Long, muted: Boolean): CaptureSnapshot {
        samples += count
        if (muted) mutedSamples += count
        longestGapMs = max(longestGapMs, nowMs - lastReadMs)
        lastReadMs = nowMs
        return CaptureSnapshot(
            levelDb = levelDb(buffer, count),
            elapsedMs = nowMs - startMs,
            audioMs = samples * 1000 / SAMPLE_RATE,
            longestGapMs = longestGapMs,
            mutedMs = mutedSamples * 1000 / SAMPLE_RATE,
            restarts = restarts,
            muted = muted,
        )
    }
}

/** RMS level relative to full scale: 0 dB is the loudest possible signal. */
fun levelDb(buffer: ShortArray, count: Int): Float {
    if (count <= 0) return SILENCE_DB
    var sum = 0.0
    for (i in 0 until count) {
        val sample = buffer[i] / 32768.0
        sum += sample * sample
    }
    val rms = sqrt(sum / count)
    return if (rms <= 0.0) SILENCE_DB else (20 * log10(rms)).toFloat().coerceIn(SILENCE_DB, 0f)
}
