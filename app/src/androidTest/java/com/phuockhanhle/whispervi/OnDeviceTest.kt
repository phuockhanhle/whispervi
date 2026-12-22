package com.phuockhanhle.whispervi

import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.phuockhanhle.whispervi.core.Language
import com.phuockhanhle.whispervi.core.Pipeline
import com.phuockhanhle.whispervi.core.PipelineEvent
import com.phuockhanhle.whispervi.core.pcm16ToFloat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Collections

/** Runs the real models on Android. CI adds fr.mp3 and fr.mp4 to the test assets. */
@RunWith(AndroidJUnit4::class)
class OnDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Before
    fun downloadModels() {
        val models = models(context)
        models.download(models.missing()) { _, _ -> }
        assertTrue(models.missing().isEmpty())
    }

    @Test
    fun transcribesAndTranslatesSpeech() {
        for (language in Language.entries) {
            val bytes = context.assets.open("selftest/${language.code}.wav").use { it.readBytes() }
            val samples = pcm16ToFloat(bytes.copyOfRange(44, bytes.size))
            val events = Collections.synchronizedList(ArrayList<PipelineEvent>())
            val pipeline = Pipeline({ loadEngines(models(context), language) }, partials = false) { events += it }
            samples.toList().chunked(1600).forEach { pipeline.put(it.toFloatArray()) }
            pipeline.finish()
            events.forEach { Log.i(TAG, it.toString()) }
            assertTrue(events.none { it is PipelineEvent.Failed })
            assertTrue(events.any { it is PipelineEvent.Transcribed && it.text.length > 10 })
            assertTrue(events.any { it is PipelineEvent.Translated && it.text.length > 10 })
        }
    }

    @Test
    fun keepsRecordingWithTheScreenOff() {
        shell("pm grant ${context.packageName} android.permission.RECORD_AUDIO")
        val before = sessions(context).list().size
        openApp()
        startWork(Request.Listen(Language.ENGLISH, keepAudio = true))
        waitFor("listening", 90_000) { WorkService.state.value.phase == Phase.RUNNING }
        shell("input keyevent KEYCODE_HOME")
        shell("input keyevent KEYCODE_SLEEP")
        SystemClock.sleep(60_000)
        val state = WorkService.state.value
        Log.i(TAG, "SCREEN OFF: captured ${state.capture.captureRatio}, ${state.capture}, memory ${state.peakMemoryMb} MB")
        assertNull(state.error)
        assertTrue("captured ${state.capture.captureRatio}", state.capture.captureRatio > 0.95f)
        instrumentation.runOnMainSync { WorkService.stop(context) }
        waitFor("stopped", 30_000) { !WorkService.state.value.active }
        val saved = sessions(context).list()
        assertEquals(before + 1, saved.size)
        assertTrue(saved.first().audio!!.length() > 16_000 * 2 * 55)
    }

    /** CI makes these from the French clip: 44.1 kHz stereo MP3, and 48 kHz AAC in a video. */
    @Test
    fun importsCompressedFiles() {
        openApp()
        for (name in listOf("fr.mp3", "fr.mp4")) {
            val file = File(context.cacheDir, name)
            instrumentation.context.assets.open(name).use { input -> file.outputStream().use { input.copyTo(it) } }
            startWork(Request.Import(Language.FRENCH, Uri.fromFile(file), name))
            waitFor("imported", 180_000) { !WorkService.state.value.active }
            assertNull(WorkService.state.value.error)
            val saved = sessions(context).list().first()
            Log.i(TAG, "IMPORTED $name: ${saved.toText().replace('\n', ' ')}")
            assertEquals(name, saved.title)
            assertTrue(saved.toText(), "romaine" in saved.toText().lowercase())
            assertTrue(saved.lines.all { !it.translation.isNullOrBlank() })
        }
    }

    @Test
    fun damagedFileGivesAnErrorInsteadOfCrashing() {
        openApp()
        val file = File(context.cacheDir, "bad.mp3").apply { writeBytes(ByteArray(5000) { it.toByte() }) }
        startWork(Request.Import(Language.FRENCH, Uri.fromFile(file), "bad.mp3"))
        waitFor("finished", 90_000) { !WorkService.state.value.active }
        assertTrue(WorkService.state.value.error!!.startsWith("This file could not"))
        assertTrue(sessions(context).list().none { it.title == "bad.mp3" })
    }

    @Test
    fun selfTestWritesAReport() {
        openApp()
        startWork(Request.SelfTest(60_000))
        waitFor("finished", 240_000) { !WorkService.state.value.active }
        val report = reportFile(context).readText()
        report.lines().forEach { Log.i(TAG, "REPORT $it") }
        assertTrue("Length: 0:01:00" in report)
        assertTrue("English: " in report && "French: " in report)
    }

    /** Returns once Android has really started the service. */
    private fun startWork(request: Request) {
        waitFor("idle", 30_000) { !WorkService.state.value.active }
        instrumentation.runOnMainSync { WorkService.start(context, request) }
        waitFor("started", 10_000) { WorkService.state.value.request == request }
    }

    private fun openApp() {
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    private fun shell(command: String) {
        instrumentation.uiAutomation.executeShellCommand(command).use {
            ParcelFileDescriptor.AutoCloseInputStream(it).readBytes()
        }
    }

    private fun waitFor(what: String, timeoutMs: Long, done: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (!done()) {
            check(SystemClock.elapsedRealtime() < end) { "Not $what: ${WorkService.state.value}" }
            SystemClock.sleep(200)
        }
    }

    private companion object {
        const val TAG = "WhisperViTest"
    }
}
