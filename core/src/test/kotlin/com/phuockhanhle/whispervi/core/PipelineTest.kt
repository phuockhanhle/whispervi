package com.phuockhanhle.whispervi.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch

class PipelineTest {
    /** Treats every non-zero sample as speech. */
    private class FakeDetector : SpeechDetector {
        private var at = 0L
        private var start = 0L
        private val current = ArrayList<Float>()
        private val done = ArrayList<Speech>()
        override val speaking get() = current.isNotEmpty()

        override fun accept(samples: FloatArray) {
            for (s in samples) {
                if (s != 0f) {
                    if (current.isEmpty()) start = at
                    current += s
                } else {
                    flush()
                }
                at++
            }
        }

        override fun flush() {
            if (current.isNotEmpty()) done += Speech(start, current.toFloatArray())
            current.clear()
        }

        override fun drain() = done.toList().also { done.clear() }
        override fun close() = Unit
    }

    private class FakeTranscriber(val work: () -> Unit = {}) : Transcriber {
        override fun transcribe(samples: FloatArray): String {
            work()
            return "heard ${samples.size}"
        }
        override fun close() = Unit
    }

    private class FakeTranslator(val work: () -> Unit = {}) : Translator {
        override fun translate(text: String): String {
            work()
            return "vi:$text"
        }
        override fun close() = Unit
    }

    private fun speech(n: Int = 1600) = FloatArray(n) { 0.5f }
    private fun silence(n: Int = 1600) = FloatArray(n)

    private fun run(
        translator: Translator = FakeTranslator(),
        transcriber: Transcriber = FakeTranscriber(),
        partials: Boolean = false,
        feed: (Pipeline) -> Unit,
    ): List<PipelineEvent> {
        val events = Collections.synchronizedList(ArrayList<PipelineEvent>())
        val p = Pipeline({ Pipeline.Engines(FakeDetector(), transcriber, translator) }, partials) { events += it }
        feed(p)
        p.finish()
        return events.toList()
    }

    @Test(timeout = 10_000)
    fun everySentenceIsTranscribedAndTranslatedInOrder() {
        val events = run { p -> repeat(5) { p.put(speech()); p.put(silence()) } }
        val heard = events.filterIsInstance<PipelineEvent.Transcribed>()
        assertEquals(listOf(0L, 200L, 400L, 600L, 800L), heard.map { it.startMs })
        assertEquals((0..4).toList(), events.filterIsInstance<PipelineEvent.Translated>().map { it.id })
    }

    @Test(timeout = 10_000)
    fun sentencesStartEarlyButNeverOverlap() {
        val events = run { p ->
            p.put(silence(16_000)); p.put(speech()); p.put(silence()); p.put(speech()); p.put(silence())
        }
        // 0.3 s (4800 samples) before the first, but only the 0.1 s gap before the second.
        assertEquals(
            listOf("heard 6400", "heard 3200"),
            events.filterIsInstance<PipelineEvent.Transcribed>().map { it.text },
        )
    }

    @Test(timeout = 10_000)
    fun unfinishedSpeechIsKeptWhenRecordingStops() {
        val events = run { it.put(speech()) }
        assertEquals("vi:heard 1600", events.filterIsInstance<PipelineEvent.Translated>().single().text)
    }

    @Test(timeout = 10_000)
    fun translationFailureIsReportedAndDoesNotHang() {
        val events = run(FakeTranslator { error("broken") }) { p -> repeat(700) { p.put(speech()); p.put(silence()) } }
        assertEquals("broken", events.filterIsInstance<PipelineEvent.Failed>().single().message)
    }

    @Test(timeout = 10_000)
    fun loadingFailureIsReportedAndDoesNotHang() {
        val events = Collections.synchronizedList(ArrayList<PipelineEvent>())
        val p = Pipeline({ error("no model") }, false) { events += it }
        repeat(700) { p.put(speech()) }
        p.finish()
        assertEquals(listOf<PipelineEvent>(PipelineEvent.Failed("no model")), events)
    }

    @Test(timeout = 10_000)
    fun slowPhoneDropsAudioInsteadOfFillingMemory() {
        val gate = CountDownLatch(1)
        run(transcriber = FakeTranscriber { gate.await() }) { p ->
            p.offer(speech()); p.offer(silence())
            repeat(1000) { p.offer(silence()) }
            assertTrue(p.droppedMs > 0)
            assertTrue(p.backlogMs <= 60_000)
            gate.countDown()
        }
    }

    @Test(timeout = 10_000)
    fun provisionalTextAppearsDuringLongSpeech() {
        val events = run(partials = true) { p -> repeat(40) { p.put(speech()); Thread.sleep(3) } }
        assertTrue(events.any { it is PipelineEvent.Partial && it.text.isNotEmpty() })
    }
}
