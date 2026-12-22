package com.phuockhanhle.whispervi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureStatsTest {
    private val frame = ShortArray(1600)

    @Test
    fun silenceIsAtTheFloor() {
        assertEquals(SILENCE_DB, levelDb(frame, frame.size), 0f)
        assertEquals(SILENCE_DB, levelDb(frame, 0), 0f)
    }

    @Test
    fun halfScaleIsAboutMinusSixDb() {
        assertEquals(-6.02f, levelDb(ShortArray(1600) { 16384 }, 1600), 0.01f)
    }

    @Test
    fun continuousAudioIsFullyCaptured() {
        val stats = CaptureStats(0)
        var last = CaptureSnapshot()
        for (i in 1..600) last = stats.onAudio(frame, 1600, i * 100L, muted = false)
        assertEquals(60_000, last.audioMs)
        assertEquals(1f, last.captureRatio, 0.001f)
        assertEquals(100, last.longestGapMs)
    }

    @Test
    fun lostAudioLowersTheRatio() {
        val stats = CaptureStats(0)
        stats.onAudio(frame, 1600, 100, muted = false)
        val last = stats.onAudio(frame, 1600, 1000, muted = false)
        assertEquals(0.2f, last.captureRatio, 0.001f)
        assertEquals(900, last.longestGapMs)
    }

    @Test
    fun mutedTimeAndRestartsAreCounted() {
        val stats = CaptureStats(0)
        stats.onAudio(frame, 1600, 100, muted = true)
        stats.onRestart()
        val last = stats.onAudio(frame, 1600, 200, muted = false)
        assertEquals(100, last.mutedMs)
        assertEquals(1, last.restarts)
        assertTrue(!last.muted)
    }
}
