package com.phuockhanhle.whispervi.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfTestReportTest {
    private fun report(latency: Long, ranMs: Long = 120_000, dropped: Long = 0) = SelfTestReport(
        app = "0.3.0", device = "Test phone", plannedMs = 120_000, ranMs = ranMs,
        runs = listOf(
            SelfTestReport.Run(
                Language.ENGLISH, 4000, 60_000,
                List(40) { PipelineEvent.Transcribed(it, it * 5000L, it * 5000L + 4000, "Hello.", 200) },
                List(40) { PipelineEvent.Translated(it, "Xin chào.", if (it < 20) 300L else 600L, latency) },
            ),
        ),
        droppedMs = dropped, peakMemoryMb = 1500,
        battery = SelfTestReport.Battery(80, 79, 30f, 34.5f, false), heatWarning = "none",
    )

    @Test
    fun goodResultPasses() {
        val text = report(1200).toText()
        assertTrue(text, text.startsWith("WhisperVi self-test: PASSED"))
        assertTrue(text, "typical 1200 ms" in text)
        assertTrue(text, "20.0 times faster than speech" in text)
        assertTrue(text, "start to end: 300 ms to 600 ms" in text)
    }

    @Test
    fun everyProblemIsListed() {
        assertEquals(3, report(3500, ranMs = 60_000, dropped = 10).problems.size)
    }

    @Test
    fun percentileUsesRealResults() {
        val values = (1L..20L).toList().shuffled()
        assertEquals(10L, values.percentile(0.5))
        assertEquals(19L, values.percentile(0.95))
        assertNull(emptyList<Long>().percentile(0.5))
    }
}
