package com.phuockhanhle.whispervi.cli

import com.phuockhanhle.whispervi.core.Language
import com.phuockhanhle.whispervi.core.Models
import com.phuockhanhle.whispervi.core.OnnxTranslator
import com.phuockhanhle.whispervi.core.Pipeline
import com.phuockhanhle.whispervi.core.PipelineEvent
import com.phuockhanhle.whispervi.core.SAMPLE_RATE
import com.phuockhanhle.whispervi.core.Session
import com.phuockhanhle.whispervi.core.TranscriptLine
import com.phuockhanhle.whispervi.core.Tuning
import com.phuockhanhle.whispervi.core.clock
import java.io.File
import java.io.PrintStream
import java.util.Locale
import kotlin.math.ceil
import kotlin.system.exitProcess

private val HELP = """Usage: ./whispervi AUDIO_FILE --lang en|fr [options]
       ./whispervi --text "Bonjour." --lang fr

Transcribes a recording and translates it into Vietnamese on this computer.

  --lang en|fr    Language spoken in the file (required)
  --text TEXT     Translate this text and skip speech recognition
  --lines FILE    Translate each line of a text file
  --out FILE      Also save the result as text
  --realtime      Play the file at normal speed, to measure live latency
  --beams N       Translation search width, 1 to 4 (default: ${Tuning.BEAMS})
  --models DIR    Model folder (default: ~/.cache/whispervi)

The first run downloads the models. Later runs work offline."""

private class Options(
    val file: File?, val text: List<String>?, val language: Language,
    val out: File?, val realtime: Boolean, val models: File, val beams: Int,
)

private fun parse(args: Array<String>): Options {
    var file: File? = null
    var text: List<String>? = null
    var language: Language? = null
    var out: File? = null
    var realtime = false
    var beams = Tuning.BEAMS
    var models = File(System.getProperty("user.home"), ".cache/whispervi")
    val rest = args.toMutableList()
    fun value(flag: String) = rest.removeFirstOrNull() ?: throw UsageError("$flag needs a value")
    while (rest.isNotEmpty()) {
        when (val arg = rest.removeAt(0)) {
            "--lang" -> language = value(arg).let { Language.fromCode(it) ?: throw UsageError("Unknown language: $it") }
            "--text" -> text = listOf(value(arg))
            "--lines" -> text = File(value(arg)).also { if (!it.isFile) throw UsageError("File not found: $it") }.readLines()
            "--out" -> out = File(value(arg))
            "--models" -> models = File(value(arg))
            "--beams" -> beams = value(arg).toIntOrNull()?.takeIf { it in 1..4 } ?: throw UsageError("--beams must be 1 to 4")
            "--realtime" -> realtime = true
            else -> {
                if (arg.startsWith("--")) throw UsageError("Unknown option: $arg")
                if (file != null) throw UsageError("Only one audio file at a time")
                file = File(arg)
            }
        }
    }
    if ((file == null) == (text == null)) throw UsageError("Give one audio file, or --text")
    if (file != null && !file.isFile) throw UsageError("File not found: $file")
    return Options(file, text, language ?: throw UsageError("--lang en or --lang fr is required"), out, realtime, models, beams)
}

private class UsageError(message: String) : Exception(message)

fun main(args: Array<String>) {
    // Vietnamese must print correctly on Windows too.
    System.setOut(PrintStream(System.out, true, "UTF-8"))
    if (args.isEmpty() || "--help" in args || "-h" in args) {
        println(HELP)
        return
    }
    val status = try {
        run(parse(args))
    } catch (e: UsageError) {
        System.err.println("${e.message}\n\n$HELP")
        2
    } catch (e: Exception) {
        System.err.println("Error: ${e.message ?: e}")
        1
    }
    exitProcess(status)
}

private fun run(options: Options): Int {
    val models = Models(options.models)
    val missing = models.missing(translatorOnly = options.text != null)
    if (missing.isNotEmpty()) {
        System.err.println("Downloading models to ${options.models}")
        var shown = -1L
        models.download(missing) { done, total ->
            val percent = done * 100 / total
            if (percent != shown) {
                shown = percent
                System.err.print("\r$percent% of ${total / 1_000_000} MB ")
            }
        }
        System.err.println()
    }
    if (options.text != null) {
        OnnxTranslator(models.translator, options.language, beams = options.beams).use { t ->
            options.text.forEach { println(t.translate(it)) }
        }
        return 0
    }
    return transcribe(options.file!!, options, models)
}

private fun transcribe(file: File, options: Options, models: Models): Int {
    val lines = LinkedHashMap<Int, TranscriptLine>()
    val latencies = ArrayList<Long>()
    var asrMs = 0L
    var translationMs = 0L
    var error: String? = null
    val ready = java.util.concurrent.CountDownLatch(1)

    val pipeline = Pipeline(
        load = {
            try {
                Pipeline.Engines(
                    SileroDetector(models.vad), ParakeetTranscriber(models.speech),
                    OnnxTranslator(models.translator, options.language, beams = options.beams),
                ).warmUp()
            } finally {
                ready.countDown()
            }
        },
        partials = options.realtime,
    ) { event ->
        synchronized(lines) {
            when (event) {
                is PipelineEvent.Partial -> Unit
                is PipelineEvent.Transcribed -> {
                    asrMs += event.workMs
                    lines[event.id] = TranscriptLine(event.id, event.startMs, event.endMs, event.text)
                }
                is PipelineEvent.Translated -> {
                    translationMs += event.workMs
                    latencies += event.latencyMs
                    val line = lines.getValue(event.id).copy(translation = event.text)
                    lines[event.id] = line
                    println("[${clock(line.startMs)}] ${line.text}\n          ${line.translation}\n")
                }
                is PipelineEvent.Failed -> error = event.message
            }
        }
    }

    ready.await()
    val began = System.nanoTime()
    var samples = 0L
    readAudio(file, SAMPLE_RATE / 10) { chunk ->
        samples += chunk.size
        if (options.realtime) {
            val due = began + samples * 1_000_000_000 / SAMPLE_RATE
            val wait = (due - System.nanoTime()) / 1_000_000
            if (wait > 0) Thread.sleep(wait)
            pipeline.offer(chunk)
        } else {
            pipeline.put(chunk)
        }
    }
    pipeline.finish()
    val seconds = (System.nanoTime() - began) / 1e9
    error?.let { throw IllegalStateException(it) }

    if (lines.isEmpty()) println("No speech found.")
    options.out?.let {
        it.writeText(Session("", options.language, 0, lines.values.toList(), null).toText())
        System.err.println("Saved $it")
    }
    val audio = samples.toDouble() / SAMPLE_RATE
    fun number(value: Double) = String.format(Locale.ROOT, "%.1f", value)
    System.err.println("Audio ${number(audio)} s, processed in ${number(seconds)} s")
    System.err.println("Recognition ${number(asrMs / 1000.0)} s, translation ${number(translationMs / 1000.0)} s")
    if (options.realtime && latencies.isNotEmpty()) {
        val sorted = latencies.sorted()
        fun percentile(p: Double) = sorted[(ceil(p * sorted.size).toInt() - 1).coerceAtLeast(0)]
        System.err.println(
            "Latency after speech ends: p50 ${percentile(0.5)} ms, p95 ${percentile(0.95)} ms, dropped ${pipeline.droppedMs} ms",
        )
    }
    return 0
}
