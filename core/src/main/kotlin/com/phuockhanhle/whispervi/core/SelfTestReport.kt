package com.phuockhanhle.whispervi.core

import java.util.Locale
import kotlin.math.ceil

/** Nearest-rank percentile: the value that a share [p] of the results do not exceed. */
fun List<Long>.percentile(p: Double): Long? =
    if (isEmpty()) null else sorted()[(ceil(p * size).toInt() - 1).coerceAtLeast(0)]

/** What the self-test measured. [toText] is made to be shared, so it holds no personal data. */
data class SelfTestReport(
    val app: String,
    val device: String,
    val plannedMs: Long,
    val ranMs: Long,
    val runs: List<Run>,
    val droppedMs: Long,
    val peakMemoryMb: Int,
    val battery: Battery,
    val heatWarning: String,
    val error: String? = null,
) {
    data class Battery(val startPercent: Int, val endPercent: Int, val startC: Float, val maxC: Float, val charging: Boolean)

    data class Run(
        val language: Language,
        val loadMs: Long,
        val audioMs: Long,
        val transcribed: List<PipelineEvent.Transcribed>,
        val translated: List<PipelineEvent.Translated>,
    )

    private val delays get() = runs.flatMap { r -> r.translated.map { it.latencyMs } }

    val problems: List<String> = buildList {
        error?.let { add(it) }
        if (ranMs < plannedMs * 9 / 10) add("Stopped early")
        if (delays.isEmpty()) add("Nothing was translated")
        delays.percentile(0.95)?.let { if (it > MAX_DELAY_MS) add("Slowest 5% of translations took over 3 s") }
        if (droppedMs > 0) add("The phone could not keep up, so some speech was skipped")
        if (peakMemoryMb > MAX_MEMORY_MB) add("Used more than 2 GB of memory")
    }

    fun toText(): String = buildString {
        appendLine("WhisperVi self-test: ${if (problems.isEmpty()) "PASSED" else "PROBLEMS FOUND"}")
        problems.forEach { appendLine("- $it") }
        appendLine()
        appendLine("App: $app")
        appendLine("Phone: $device")
        appendLine("Length: ${clock(ranMs)} of ${clock(plannedMs)}")
        appendLine("Translation delay: typical ${ms(delays.percentile(0.5))}, slowest 5% ${ms(delays.percentile(0.95))}")
        slowdown()?.let { appendLine("Translation time, start to end: $it") }
        appendLine("Skipped speech: $droppedMs ms")
        appendLine("Peak memory: $peakMemoryMb MB")
        appendLine("Battery: ${battery.startPercent}% to ${battery.endPercent}%" + if (battery.charging) " (charging)" else "")
        appendLine("Battery temperature: ${one(battery.startC)} C at start, ${one(battery.maxC)} C at most")
        appendLine("Android heat warning: $heatWarning")
        for (run in runs) {
            appendLine()
            appendLine("${run.language.label}: ${run.translated.size} sentences, models loaded in ${ms(run.loadMs)}")
            val spoken = run.transcribed.sumOf { it.endMs - it.startMs }
            if (spoken > 0) {
                val work = run.transcribed.sumOf { it.workMs }
                appendLine("  Recognition: ${one(spoken.toFloat() / work.coerceAtLeast(1))} times faster than speech")
            }
            appendLine("  Translation: typical ${ms(run.translated.map { it.workMs }.percentile(0.5))}")
            // The test clips repeat, so the first few lines show them all.
            for (line in run.transcribed.distinctBy { it.text }.take(4)) {
                appendLine("  > ${line.text}")
                run.translated.firstOrNull { it.id == line.id }?.let { appendLine("    ${it.text}") }
            }
        }
    }

    /** Compares the first and last quarter within the longest run, to reveal overheating. */
    private fun slowdown(): String? {
        val work = runs.maxByOrNull { it.translated.size }?.translated.orEmpty().map { it.workMs }
        val quarter = work.size / 4
        if (quarter < 5) return null
        return "${ms(work.take(quarter).percentile(0.5))} to ${ms(work.takeLast(quarter).percentile(0.5))}"
    }

    private fun ms(value: Long?) = if (value == null) "-" else "$value ms"
    private fun one(value: Float) = String.format(Locale.ROOT, "%.1f", value)

    private companion object {
        const val MAX_DELAY_MS = 3000
        const val MAX_MEMORY_MB = 2048
    }
}
