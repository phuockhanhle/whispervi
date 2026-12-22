package com.phuockhanhle.whispervi.core

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Turns interleaved audio of any rate and channel count into 16 kHz mono, piece by piece.
 * Uses a windowed-sinc filter, because simply skipping samples would fold high
 * frequencies into the speech range and cause recognition mistakes.
 */
class Resampler(rate: Int, private val channels: Int) {
    private val up: Int
    private val down: Int
    private val half: Int
    private val filters: Array<FloatArray>?

    private var pending = FloatArray(0) // Mono input still needed. Starts with silence.
    private var pendingStart: Long
    private var produced = 0L

    init {
        require(rate > 0 && channels > 0)
        val divisor = gcd(rate, SAMPLE_RATE)
        up = SAMPLE_RATE / divisor
        down = rate / divisor
        val cutoff = min(1.0, SAMPLE_RATE.toDouble() / rate) * 0.95
        half = ceil(ZERO_CROSSINGS / cutoff).toInt()
        filters = if (up == down) null else Array(up) { phase -> filter(phase.toDouble() / up, cutoff) }
        pending = FloatArray(half)
        pendingStart = -half.toLong()
    }

    private fun filter(fraction: Double, cutoff: Double): FloatArray {
        val taps = DoubleArray(half * 2) { i ->
            val x = i - half + 1 - fraction
            val window = if (x <= -half || x >= half) 0.0 else 0.5 + 0.5 * cos(PI * x / half)
            val sinc = if (x == 0.0) 1.0 else sin(PI * cutoff * x) / (PI * cutoff * x)
            sinc * window
        }
        val sum = taps.sum()
        return FloatArray(taps.size) { (taps[it] / sum).toFloat() }
    }

    /** [samples] must hold whole frames: one value per channel. */
    fun accept(samples: FloatArray): FloatArray {
        val mono = FloatArray(samples.size / channels) { frame ->
            var sum = 0f
            for (c in 0 until channels) sum += samples[frame * channels + c]
            sum / channels
        }
        if (filters == null) return mono
        pending += mono
        val end = pendingStart + pending.size
        val out = ArrayList<Float>(mono.size * up / down + 1)
        while (true) {
            val centre = produced * down / up
            if (centre + half >= end) break
            val taps = filters[(produced * down % up).toInt()]
            val first = (centre - half + 1 - pendingStart).toInt()
            var sum = 0f
            for (i in taps.indices) sum += taps[i] * pending[first + i]
            out += sum
            produced++
        }
        val keepFrom = (produced * down / up - half + 1 - pendingStart).toInt().coerceIn(0, pending.size)
        pending = pending.copyOfRange(keepFrom, pending.size)
        pendingStart += keepFrom
        return out.toFloatArray()
    }

    /** The last few milliseconds, which were waiting for audio that will not come. */
    fun finish(): FloatArray = if (filters == null) FloatArray(0) else accept(FloatArray(half * channels))

    private companion object {
        const val ZERO_CROSSINGS = 16
        tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
    }
}

/** Little-endian 16-bit samples as floats between -1 and 1. */
fun pcm16ToFloat(bytes: ByteArray, count: Int = bytes.size): FloatArray = FloatArray(count / 2) { i ->
    ((bytes[i * 2].toInt() and 0xff) or (bytes[i * 2 + 1].toInt() shl 8)) / 32768f
}
