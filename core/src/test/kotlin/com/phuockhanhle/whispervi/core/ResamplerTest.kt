package com.phuockhanhle.whispervi.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class ResamplerTest {
    private fun tone(hz: Double, rate: Int, channels: Int, seconds: Int = 1) =
        FloatArray(rate * seconds * channels) { sin(2 * PI * hz * (it / channels) / rate).toFloat() }

    private fun convert(input: FloatArray, rate: Int, channels: Int, frames: Int): FloatArray {
        val r = Resampler(rate, channels)
        val parts = input.toList().chunked(frames * channels).map { r.accept(it.toFloatArray()) } + r.finish()
        return parts.flatMap { it.toList() }.toFloatArray()
    }

    @Test
    fun speechFrequenciesSurviveEveryCommonRate() {
        for (rate in listOf(8_000, 11_025, 22_050, 24_000, 32_000, 44_100, 48_000, 96_000)) {
            val out = convert(tone(1000.0, rate, 2), rate, 2, 1000)
            assertEquals("length at $rate", 16_000.0, out.size.toDouble(), 2.0)
            for (i in 200 until 15_800) {
                val want = sin(2 * PI * 1000 * i / 16_000)
                assertTrue("$rate at $i: ${out[i]} instead of $want", abs(out[i] - want) < 0.02)
            }
        }
    }

    @Test
    fun soundTooHighForSpeechIsRemovedInsteadOfFolded() {
        val out = convert(tone(12_000.0, 48_000, 1), 48_000, 1, 480)
        val rms = sqrt(out.drop(200).dropLast(200).map { it * it }.average())
        assertTrue("leaked $rms", rms < 0.005)
    }

    @Test
    fun resultDoesNotDependOnHowTheInputIsCut() {
        val input = tone(700.0, 44_100, 1)
        assertArrayEquals(convert(input, 44_100, 1, 44_100), convert(input, 44_100, 1, 37), 1e-6f)
    }

    @Test
    fun matchingAudioPassesThroughUntouched() {
        val input = tone(440.0, 16_000, 1)
        assertArrayEquals(input, convert(input, 16_000, 1, 1600), 0f)
    }
}
