package com.phuockhanhle.whispervi

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import com.phuockhanhle.whispervi.core.Language
import com.phuockhanhle.whispervi.core.Pipeline
import com.phuockhanhle.whispervi.core.PipelineEvent
import com.phuockhanhle.whispervi.core.SAMPLE_RATE
import com.phuockhanhle.whispervi.core.SelfTestReport
import com.phuockhanhle.whispervi.core.pcm16ToFloat
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.math.max

fun reportFile(context: Context) = File(context.filesDir, "self-test.txt")

/**
 * Plays bundled recordings into the real pipeline at normal speed, half the time in each
 * language, and measures how this phone copes. The microphone is not used.
 */
class SelfTestWork(
    private val context: Context,
    private val durationMs: Long,
    private val host: Work.Host,
) : Work {
    @Volatile private var stopped = false
    @Volatile private var error: String? = null
    private val phone = PhoneMonitor(context)
    private var ranMs = 0L
    private var droppedMs = 0L

    override fun start() {
        thread(name = "self-test") {
            val runs = ArrayList<SelfTestReport.Run>()
            try {
                for (language in Language.entries) {
                    if (!stopped && error == null) runs += run(language, durationMs / Language.entries.size)
                }
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            }
            phone.sample()
            val text = SelfTestReport(
                app = BuildConfig.VERSION_NAME,
                device = "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}",
                plannedMs = durationMs, ranMs = ranMs, runs = runs, droppedMs = droppedMs,
                peakMemoryMb = phone.peakMemoryMb, battery = phone.battery(), heatWarning = phone.heatWarning(),
                error = error,
            ).toText()
            runCatching { reportFile(context).writeText(text) }
            host.update { copy(report = text) }
            host.done()
        }
    }

    override fun stop() {
        stopped = true
        host.update { copy(phase = Phase.FINISHING) }
    }

    private fun run(language: Language, lengthMs: Long): SelfTestReport.Run {
        val transcribed = Collections.synchronizedList(ArrayList<PipelineEvent.Transcribed>())
        val translated = Collections.synchronizedList(ArrayList<PipelineEvent.Translated>())
        val ready = CountDownLatch(1)
        val clip = clip(language)
        // Sentence numbers start again with each language, so the previous ones must go.
        host.update { copy(lines = emptyList(), partial = "") }

        val began = SystemClock.elapsedRealtime()
        val pipeline = Pipeline(
            load = { try { loadEngines(models(context), language) } finally { ready.countDown() } },
            partials = true,
        ) { event ->
            when (event) {
                is PipelineEvent.Transcribed -> transcribed += event
                is PipelineEvent.Translated -> translated += event
                is PipelineEvent.Failed -> error = event.message
                is PipelineEvent.Partial -> Unit
            }
            host.update { with(event) }
        }
        ready.await()
        val loadMs = SystemClock.elapsedRealtime() - began
        host.update { if (phase == Phase.LOADING) copy(phase = Phase.RUNNING) else this }

        val played = play(clip, lengthMs, pipeline)
        pipeline.finish()
        droppedMs += pipeline.droppedMs
        return SelfTestReport.Run(language, loadMs, played, transcribed.toList(), translated.toList())
    }

    /** Repeats the clip in real time, as if someone were speaking. Returns the time played. */
    private fun play(clip: FloatArray, lengthMs: Long, pipeline: Pipeline): Long {
        val began = SystemClock.elapsedRealtime()
        val before = ranMs
        val step = SAMPLE_RATE / 10
        var sent = 0L
        while (!stopped && error == null && sent * 1000 / SAMPLE_RATE < lengthMs) {
            pipeline.offer(FloatArray(step) { clip[((sent + it) % clip.size).toInt()] })
            sent += step
            val playedMs = sent * 1000 / SAMPLE_RATE
            ranMs = before + playedMs
            if (playedMs % 1000 == 0L) {
                if (playedMs % 5000 == 0L) phone.sample()
                host.update {
                    copy(
                        progress = ranMs.toFloat() / durationMs, backlogMs = pipeline.backlogMs,
                        droppedMs = this@SelfTestWork.droppedMs + pipeline.droppedMs, peakMemoryMb = phone.peakMemoryMb,
                    )
                }
            }
            val wait = began + playedMs - SystemClock.elapsedRealtime()
            if (wait > 0) SystemClock.sleep(wait)
        }
        return sent * 1000 / SAMPLE_RATE
    }

    /** The recording, then a pause so its last sentence ends. */
    private fun clip(language: Language): FloatArray {
        val wav = context.assets.open("selftest/${language.code}.wav").use { it.readBytes() }
        return pcm16ToFloat(wav.copyOfRange(WAV_HEADER, wav.size)) + FloatArray(SAMPLE_RATE * 3 / 2)
    }

    private companion object {
        const val WAV_HEADER = 44
    }
}

/** Tracks memory, battery and heat during a self-test. */
private class PhoneMonitor(private val context: Context) {
    var peakMemoryMb = 0
        private set
    private val first = readBattery()
    private var last = first
    private var maxTenths = first.tenths
    private var charging = first.charging
    private var worstHeat = 0

    private class Reading(val percent: Int, val tenths: Int, val charging: Boolean)

    fun sample() {
        peakMemoryMb = max(peakMemoryMb, residentMemoryMb())
        last = readBattery()
        maxTenths = max(maxTenths, last.tenths)
        charging = charging || last.charging
        worstHeat = max(worstHeat, context.getSystemService(PowerManager::class.java).currentThermalStatus)
    }

    fun battery() = SelfTestReport.Battery(first.percent, last.percent, first.tenths / 10f, maxTenths / 10f, charging)

    fun heatWarning() = listOf("none", "light", "moderate", "severe", "critical", "emergency", "shutdown")
        .getOrElse(worstHeat) { "unknown" }

    private fun readBattery(): Reading {
        val i = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) ?: 0
        val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        return Reading(
            level * 100 / scale.coerceAtLeast(1),
            i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0,
            (i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0,
        )
    }
}
