package com.phuockhanhle.whispervi.core

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

sealed interface PipelineEvent {
    /** Provisional text for speech still in progress. It will be replaced. */
    data class Partial(val text: String) : PipelineEvent
    data class Transcribed(
        val id: Int, val startMs: Long, val endMs: Long, val text: String, val workMs: Long,
    ) : PipelineEvent
    /** [latencyMs] runs from the end of speech to the finished translation. */
    data class Translated(val id: Int, val text: String, val workMs: Long, val latencyMs: Long) : PipelineEvent
    data class Failed(val message: String) : PipelineEvent
}

/**
 * Audio -> speech detection -> transcript -> translation.
 *
 * Recognition and translation run on separate threads, so a slow translation never
 * delays the transcript. The audio queue is bounded: if the phone cannot keep up,
 * audio is dropped and counted instead of memory growing without limit.
 */
class Pipeline(
    private val load: () -> Engines,
    private val partials: Boolean,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val onEvent: (PipelineEvent) -> Unit,
) {
    class Engines(val detector: SpeechDetector, val transcriber: Transcriber, val translator: Translator) : AutoCloseable {
        /** The first run of a model is slow. Doing it while loading keeps it out of the first sentence. */
        fun warmUp() = apply {
            transcriber.transcribe(FloatArray(SAMPLE_RATE))
            translator.translate("OK.")
        }

        override fun close() {
            detector.close()
            transcriber.close()
            translator.close()
        }
    }

    private class Chunk(val samples: FloatArray, val arrivedMs: Long)
    private class Line(val id: Int, val text: String, val spokenMs: Long)

    private val audio = ArrayBlockingQueue<Chunk>(QUEUE_CHUNKS)
    private val lines = LinkedBlockingQueue<Line>()
    private val dropped = AtomicLong()
    @Volatile private var failed = false
    @Volatile private var cancelled = false
    private val worker = thread(name = "speech") { runSpeech() }

    /** Audio waiting to be processed. Steady growth means the phone is too slow. */
    val backlogMs get() = audio.sumOf { it.samples.size.toLong() } * 1000 / SAMPLE_RATE
    val droppedMs get() = dropped.get() * 1000 / SAMPLE_RATE

    /** For live audio: never blocks the microphone. */
    fun offer(samples: FloatArray) {
        if (samples.isEmpty()) return
        if (!audio.offer(Chunk(samples, clockMs()))) dropped.addAndGet(samples.size.toLong())
    }

    /** For files: waits until there is room. */
    fun put(samples: FloatArray) {
        if (samples.isNotEmpty()) waitToAdd(Chunk(samples, clockMs()))
    }

    private fun waitToAdd(chunk: Chunk) {
        while (!failed && !audio.offer(chunk, 100, TimeUnit.MILLISECONDS)) Unit
    }

    /** Processes everything received so far, then frees the models. */
    fun finish() {
        waitToAdd(Chunk(FloatArray(0), clockMs())) // An empty chunk marks the end.
        worker.join()
    }

    fun cancel() {
        cancelled = true
        audio.clear()
        audio.offer(Chunk(FloatArray(0), clockMs()))
    }

    private fun runSpeech() {
        try {
            load().use { engines ->
                val translation = thread(name = "translation") { runTranslation(engines.translator) }
                try {
                    listen(engines)
                } finally {
                    lines.put(Line(END, "", 0))
                    translation.join()
                }
            }
        } catch (e: Throwable) {
            fail(e)
        }
    }

    private fun fail(e: Throwable) {
        if (failed) return
        failed = true
        audio.clear()
        audio.offer(Chunk(FloatArray(0), clockMs())) // Wakes the speech thread so it can stop.
        onEvent(PipelineEvent.Failed(e.message ?: e.javaClass.simpleName))
    }

    private fun listen(engines: Engines) {
        val detector = engines.detector
        val history = History()
        var received = 0L
        var nextId = 0
        var sincePartial = 0
        var previousEnd = 0L
        var speakingFrom = -1L

        fun emit(speech: Speech, arrivedMs: Long) {
            val began = clockMs()
            // Detection reacts slightly late, which can cut off a short first word.
            val start = maxOf(previousEnd, speech.startSample - PREROLL, 0)
            previousEnd = speech.endSample
            val text = engines.transcriber.transcribe(history.between(start, speech.startSample) + speech.samples).trim()
            if (text.none { it.isLetterOrDigit() }) return
            val id = nextId++
            onEvent(
                PipelineEvent.Transcribed(
                    id, speech.startSample * 1000 / SAMPLE_RATE, speech.endSample * 1000 / SAMPLE_RATE,
                    text, clockMs() - began,
                ),
            )
            lines.put(Line(id, text, arrivedMs - (received - speech.endSample) * 1000 / SAMPLE_RATE))
        }

        while (!cancelled && !failed) {
            val chunk = audio.take()
            if (chunk.samples.isEmpty()) {
                detector.flush()
                if (!cancelled) detector.drain().forEach { emit(it, chunk.arrivedMs) }
                return
            }
            received += chunk.samples.size
            detector.accept(chunk.samples)
            history.add(chunk.samples)
            val done = detector.drain()
            if (done.isNotEmpty()) {
                done.forEach { emit(it, chunk.arrivedMs) }
                sincePartial = 0
                speakingFrom = -1
                onEvent(PipelineEvent.Partial(""))
            } else if (partials && detector.speaking) {
                if (speakingFrom < 0) speakingFrom = maxOf(previousEnd, received - chunk.samples.size - PREROLL)
                sincePartial += chunk.samples.size
                // Skip provisional text whenever there is real work waiting.
                if (sincePartial >= PARTIAL_EVERY && audio.size <= 2) {
                    sincePartial = 0
                    onEvent(PipelineEvent.Partial(engines.transcriber.transcribe(history.between(speakingFrom, received)).trim()))
                }
            }
        }
    }

    private fun runTranslation(translator: Translator) {
        try {
            while (true) {
                val line = lines.take()
                if (line.id == END || cancelled) return
                val began = clockMs()
                val text = translator.translate(line.text)
                val now = clockMs()
                onEvent(PipelineEvent.Translated(line.id, text, now - began, now - line.spokenMs))
            }
        } catch (e: Throwable) {
            fail(e)
        }
    }

    /** The last seconds of audio, addressed by position in the recording. */
    private class History {
        private val ring = FloatArray(SAMPLE_RATE * 15)
        private var end = 0L

        fun add(samples: FloatArray) {
            for (s in samples) ring[(end++ % ring.size).toInt()] = s
        }

        /** Whatever is still remembered of this stretch. */
        fun between(from: Long, to: Long): FloatArray {
            val start = maxOf(from, end - ring.size, 0)
            val stop = minOf(to, end)
            return FloatArray((stop - start).coerceAtLeast(0).toInt()) { ring[((start + it) % ring.size).toInt()] }
        }
    }

    private companion object {
        const val END = -1
        const val QUEUE_CHUNKS = 600 // One minute of 100 ms chunks.
        const val PARTIAL_EVERY = SAMPLE_RATE * 3 / 2
        const val PREROLL = SAMPLE_RATE * 3 / 10
    }
}
