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
        val recent = Recent()
        var received = 0L
        var nextId = 0
        var sincePartial = 0

        fun emit(speech: Speech, arrivedMs: Long) {
            val began = clockMs()
            val text = engines.transcriber.transcribe(speech.samples).trim()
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
            recent.add(chunk.samples, detector.speaking)
            val done = detector.drain()
            if (done.isNotEmpty()) {
                done.forEach { emit(it, chunk.arrivedMs) }
                recent.clear()
                sincePartial = 0
                onEvent(PipelineEvent.Partial(""))
            } else if (partials && detector.speaking) {
                sincePartial += chunk.samples.size
                // Skip provisional text whenever there is real work waiting.
                if (sincePartial >= PARTIAL_EVERY && audio.size <= 2) {
                    sincePartial = 0
                    onEvent(PipelineEvent.Partial(engines.transcriber.transcribe(recent.samples()).trim()))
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

    /** Audio of the current sentence, with a little from before it was noticed. */
    private class Recent {
        private val chunks = ArrayDeque<FloatArray>()
        private var size = 0

        fun add(samples: FloatArray, speaking: Boolean) {
            chunks += samples
            size += samples.size
            val keep = if (speaking) MAX_RECENT else PREROLL
            while (size - chunks.first().size >= keep) size -= chunks.removeFirst().size
        }

        fun samples(): FloatArray {
            val out = FloatArray(size)
            var at = 0
            for (c in chunks) {
                c.copyInto(out, at)
                at += c.size
            }
            return out
        }

        fun clear() {
            chunks.clear()
            size = 0
        }
    }

    private companion object {
        const val END = -1
        const val QUEUE_CHUNKS = 600 // One minute of 100 ms chunks.
        const val PARTIAL_EVERY = SAMPLE_RATE * 3 / 2
        const val PREROLL = SAMPLE_RATE / 2
        const val MAX_RECENT = SAMPLE_RATE * 12
    }
}
