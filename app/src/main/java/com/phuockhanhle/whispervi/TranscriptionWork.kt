package com.phuockhanhle.whispervi

import android.content.Context
import com.phuockhanhle.whispervi.core.Pipeline
import com.phuockhanhle.whispervi.core.PipelineEvent
import com.phuockhanhle.whispervi.core.SAMPLE_RATE
import com.phuockhanhle.whispervi.core.SessionWriter
import com.phuockhanhle.whispervi.core.TranscriptLine
import com.phuockhanhle.whispervi.core.WavWriter
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Transcribes, translates and saves live speech or an imported file. */
class TranscriptionWork(context: Context, request: Request, private val host: Work.Host) : Work {
    private val live = request is Request.Listen
    private val stopping = AtomicBoolean()
    private val source: AudioSource
    private val writer: SessionWriter
    private val wav: WavWriter?
    private var wavFailed = false
    private val pipeline: Pipeline
    private var received = 0L

    init {
        val now = System.currentTimeMillis()
        val store = sessions(context)
        val language = when (request) {
            is Request.Listen -> {
                writer = store.create(request.language, now)
                wav = if (request.keepAudio) writer.openAudio() else null
                source = MicSource(::onSnapshot)
                request.language
            }
            is Request.Import -> {
                writer = store.create(request.language, now, request.name)
                wav = null
                source = FileSource(context, request.uri)
                request.language
            }
            is Request.SelfTest -> error("Handled by SelfTestWork")
        }
        val models = models(context)
        pipeline = Pipeline(
            load = {
                loadEngines(models, language).also {
                    host.update { if (phase == Phase.LOADING) copy(phase = Phase.RUNNING) else this }
                }
            },
            partials = live,
            onEvent = ::onEvent,
        )
    }

    override fun start() = source.start(::onAudio) { problem ->
        if (problem != null) host.update { copy(error = problem) }
        stop()
    }

    override fun stop() {
        if (!stopping.compareAndSet(false, true)) return
        host.update { copy(phase = Phase.FINISHING) }
        thread(name = "finish") {
            source.stopAndWait()
            runCatching { wav?.close() }
            pipeline.finish()
            runCatching { writer.close() }
            host.done()
        }
    }

    private fun onAudio(samples: FloatArray) {
        if (live) {
            pipeline.offer(samples)
            keep(samples)
            return
        }
        pipeline.put(samples)
        val before = received
        received += samples.size
        if (received / SAMPLE_RATE != before / SAMPLE_RATE) {
            val total = (source as FileSource).durationMs
            val processed = received * 1000 / SAMPLE_RATE - pipeline.backlogMs
            val memory = residentMemoryMb()
            host.update {
                copy(
                    progress = if (total > 0) (processed.toFloat() / total).coerceIn(0f, 1f) else null,
                    peakMemoryMb = maxOf(peakMemoryMb, memory),
                )
            }
        }
    }

    private fun keep(samples: FloatArray) {
        if (wav == null || wavFailed) return
        try {
            wav.write(samples)
        } catch (_: IOException) {
            wavFailed = true
            host.update { copy(error = "Audio could not be saved. Your storage may be full.") }
        }
    }

    private fun onSnapshot(snapshot: CaptureSnapshot) {
        val memory = if (snapshot.audioMs % 5000 < 100) residentMemoryMb() else 0
        host.update {
            copy(
                capture = snapshot, backlogMs = pipeline.backlogMs, droppedMs = pipeline.droppedMs,
                peakMemoryMb = maxOf(peakMemoryMb, memory),
            )
        }
    }

    private fun onEvent(event: PipelineEvent) {
        // Saved here, not on the main thread, so text is safe even if the screen is busy.
        try {
            when (event) {
                is PipelineEvent.Transcribed -> writer.transcribed(event)
                is PipelineEvent.Translated -> writer.translated(event)
                else -> Unit
            }
        } catch (_: IOException) {
            host.update { copy(error = "The transcript could not be saved. Your storage may be full.") }
        }
        host.update { with(event) }
        if (event is PipelineEvent.Failed) stop()
    }
}

/** The state after a pipeline event. */
fun WorkState.with(event: PipelineEvent): WorkState = when (event) {
    is PipelineEvent.Partial -> copy(partial = event.text)
    is PipelineEvent.Transcribed ->
        copy(lines = lines + TranscriptLine(event.id, event.startMs, event.endMs, event.text), partial = "")
    is PipelineEvent.Translated -> copy(
        lines = lines.map { if (it.id == event.id) it.copy(translation = event.text) else it },
        latenciesMs = latenciesMs + event.latencyMs,
    )
    is PipelineEvent.Failed -> copy(error = "Transcription stopped: ${event.message}")
}
