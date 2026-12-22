package com.phuockhanhle.whispervi

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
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

data class ImportFile(val uri: Uri, val name: String)

class MainActivity : ComponentActivity() {
    private var micDenied by mutableStateOf(false)
    private var toSave: Session? = null
    /** A chosen or shared file, waiting for the user to confirm its language. */
    private var toImport by mutableStateOf<ImportFile?>(null)

    private val askPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            micDenied = !hasMic()
            if (!micDenied) listen()
        }

    private val saveText = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        toSave?.let { s -> uri?.let { copyTo(it) { s.toText().byteInputStream() } } }
    }

    private val saveAudio = registerForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { uri ->
        toSave?.audio?.let { audio: File -> uri?.let { copyTo(it) { audio.inputStream() } } }
    }

    private val chooseFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { toImport = ImportFile(it, nameOf(it)) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) receive(intent)
        setContent {
            WhisperViTheme {
                App(
                    micDenied = micDenied,
                    onStart = ::begin,
                    onStop = { WorkService.stop(this) },
                    onOpenSettings = ::openSettings,
                    toImport = toImport,
                    onChooseFile = { chooseFile.launch(arrayOf("audio/*", "video/*", "application/ogg")) },
                    onImportDone = { toImport = null },
                    onShare = ::shareText,
                    onSaveText = { toSave = it; saveText.launch("whispervi-${it.id}.txt") },
                    onSaveAudio = { toSave = it; saveAudio.launch("whispervi-${it.id}.wav") },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }

    override fun onResume() {
        super.onResume()
        if (hasMic()) micDenied = false
    }

    /** Another app shared a file with WhisperVi. */
    private fun receive(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        @Suppress("DEPRECATION") // The replacement is broken on Android 13.
        val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM) ?: return
        // Only files that the sending app gave us access to, never our own private ones.
        if (uri.scheme == "content") toImport = ImportFile(uri, nameOf(uri))
    }

    private fun nameOf(uri: Uri): String = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull() ?: "Imported audio"

    private fun listen() {
        val settings = Settings(this)
        WorkService.start(this, Request.Listen(settings.language, settings.keepAudio))
    }

    private fun begin() {
        if (hasMic()) {
            listen()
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

    private fun shareText(text: String) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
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
