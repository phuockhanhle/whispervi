package com.phuockhanhle.whispervi
import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.phuockhanhle.whispervi.core.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
@RunWith(AndroidJUnit4::class)
class OnDeviceTest {
    val ins = InstrumentationRegistry.getInstrumentation()
    val ctx = ins.targetContext
    fun sh(c: String): String = android.os.ParcelFileDescriptor.AutoCloseInputStream(ins.uiAutomation.executeShellCommand(c)).use { String(it.readBytes()) }
    fun shot(name: String) {
        SystemClock.sleep(2500)
        val b = ins.uiAutomation.takeScreenshot()
        val out = ByteArrayOutputStream()
        val w = 400
        Bitmap.createScaledBitmap(b, w, b.height * w / b.width, true).compress(Bitmap.CompressFormat.JPEG, 60, out)
        Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP).chunked(3000).forEachIndexed { i, s -> Log.i("SHOT", "$name $i $s") }
    }
    fun tap(x: Double, y: Double) {
        val b = ins.uiAutomation.takeScreenshot()
        sh("input tap ${(b.width * x).toInt()} ${(b.height * y).toInt()}"); SystemClock.sleep(1500)
    }
    @Test fun shots() {
        sh("pm grant ${ctx.packageName} android.permission.RECORD_AUDIO"); sh("pm grant ${ctx.packageName} android.permission.POST_NOTIFICATIONS")
        sh("wm size 1080x2340"); sh("wm density 420"); SystemClock.sleep(4000); sh("input keyevent KEYCODE_WAKEUP"); sh("wm dismiss-keyguard")
        val m = models(ctx); m.download(m.missing()) { _, _ -> }
        val f = java.io.File(ctx.cacheDir, "Interview Saint-Pierre.wav"); ctx.assets.open("selftest/fr.wav").use { i -> f.outputStream().use { i.copyTo(it) } }
        ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        shot("1ready")
        val uri = android.net.Uri.fromFile(f)
        ins.runOnMainSync { val act = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED).first() as MainActivity
            MainActivity::class.java.declaredMethods.first { it.name == "setToImport" }.apply { isAccessible = true }.invoke(act, ImportFile(uri, f.name)) }
        shot("2dialog"); sh("input keyevent KEYCODE_BACK"); SystemClock.sleep(1000)
        ins.runOnMainSync { WorkService.start(ctx, Request.Import(Language.FRENCH, uri, f.name)) }
        SystemClock.sleep(2500); shot("3running")
        while (WorkService.state.value.active) SystemClock.sleep(500)
        shot("4imported")
        ins.runOnMainSync { WorkService.start(ctx, Request.SelfTest(30_000)) }
        tap(.87, .743); SystemClock.sleep(12_000); shot("5selftest")
        while (WorkService.state.value.active) SystemClock.sleep(500)
        shot("6done"); tap(.62, .69); shot("7report")
    }
}
