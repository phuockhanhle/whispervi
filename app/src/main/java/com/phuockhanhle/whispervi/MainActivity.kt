package com.phuockhanhle.whispervi

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings as SystemSettings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.phuockhanhle.whispervi.core.Session
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {
    private var micDenied by mutableStateOf(false)
    private var toSave: Session? = null

    private val askPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            micDenied = !hasMic()
            if (!micDenied) RecordingService.start(this)
        }

    private val saveText = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        toSave?.let { s -> uri?.let { copyTo(it) { s.toText().byteInputStream() } } }
    }

    private val saveAudio = registerForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { uri ->
        toSave?.audio?.let { audio: File -> uri?.let { copyTo(it) { audio.inputStream() } } }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            WhisperViTheme {
                App(
                    micDenied = micDenied,
                    onStart = ::begin,
                    onStop = { RecordingService.stop(this) },
                    onOpenSettings = ::openSettings,
                    onShare = ::share,
                    onSaveText = { toSave = it; saveText.launch("whispervi-${it.id}.txt") },
                    onSaveAudio = { toSave = it; saveAudio.launch("whispervi-${it.id}.wav") },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (hasMic()) micDenied = false
    }

    private fun begin() {
        if (hasMic()) {
            RecordingService.start(this)
            return
        }
        val permissions = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions += Manifest.permission.POST_NOTIFICATIONS
        }
        askPermissions.launch(permissions.toTypedArray())
    }

    private fun hasMic() =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun openSettings() {
        startActivity(
            Intent(
                SystemSettings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", packageName, null),
            ),
        )
    }

    private fun share(session: Session) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, session.toText())
        startActivity(Intent.createChooser(send, null))
    }

    private fun copyTo(uri: Uri, open: () -> InputStream) {
        thread {
            val message = try {
                val output = contentResolver.openOutputStream(uri) ?: throw IOException("No access to that folder")
                output.use { out -> open().use { it.copyTo(out) } }
                "Saved"
            } catch (e: IOException) {
                "Could not save: ${e.message}"
            }
            runOnUiThread { Toast.makeText(this, message, Toast.LENGTH_SHORT).show() }
        }
    }
}
