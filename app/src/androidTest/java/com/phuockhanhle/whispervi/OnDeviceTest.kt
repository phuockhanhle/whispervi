package com.phuockhanhle.whispervi

import android.content.Intent
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.phuockhanhle.whispervi.core.Language
import com.phuockhanhle.whispervi.core.Pipeline
import com.phuockhanhle.whispervi.core.PipelineEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Collections

/** Runs the real models on Android. CI adds en.wav and fr.wav (16 kHz mono) to the test assets. */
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
            val bytes = instrumentation.context.assets.open("${language.code}.wav").use { it.readBytes() }
            val samples = FloatArray((bytes.size - 44) / 2) {
                ((bytes[44 + it * 2].toInt() and 0xff) or (bytes[45 + it * 2].toInt() shl 8)) / 32768f
            }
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
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        Settings(context).keepAudio = true
        val before = sessions(context).list().size
        instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        instrumentation.runOnMainSync { RecordingService.start(context) }
        waitFor("listening", 90_000) { RecordingService.state.value.phase == Phase.LISTENING }
        shell("input keyevent KEYCODE_HOME")
        shell("input keyevent KEYCODE_SLEEP")
        SystemClock.sleep(60_000)
        val state = RecordingService.state.value
        Log.i(TAG, "SCREEN OFF: captured ${state.capture.captureRatio}, ${state.capture}, memory ${state.peakMemoryMb} MB")
        assertNull(state.error)
        assertTrue("captured ${state.capture.captureRatio}", state.capture.captureRatio > 0.95f)
        instrumentation.runOnMainSync { RecordingService.stop(context) }
        waitFor("stopped", 30_000) { !RecordingService.state.value.active }
        val saved = sessions(context).list()
        assertEquals(before + 1, saved.size)
        assertTrue(saved.first().audio!!.length() > 16_000 * 2 * 55)
    }

    private fun shell(command: String) {
        instrumentation.uiAutomation.executeShellCommand(command).use {
            ParcelFileDescriptor.AutoCloseInputStream(it).readBytes()
        }
    }

    private fun waitFor(what: String, timeoutMs: Long, done: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (!done()) {
            check(SystemClock.elapsedRealtime() < end) { "Not $what: ${RecordingService.state.value}" }
            SystemClock.sleep(200)
        }
    }

    private companion object {
        const val TAG = "WhisperViTest"
    }
}
