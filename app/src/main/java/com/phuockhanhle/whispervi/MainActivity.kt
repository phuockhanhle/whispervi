package com.phuockhanhle.whispervi

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale

class MainActivity : ComponentActivity() {
    private var micDenied by mutableStateOf(false)

    private val askPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            micDenied = !hasMic()
            if (!micDenied) RecordingService.start(this)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            WhisperViTheme {
                val state by RecordingService.state.collectAsStateWithLifecycle()
                RecorderScreen(
                    state = state,
                    micDenied = micDenied,
                    onToggle = { if (state.running) RecordingService.stop(this) else begin() },
                    onOpenSettings = ::openSettings,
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
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", packageName, null),
            ),
        )
    }
}

@Composable
private fun WhisperViTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val colors = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = colors) {
        Surface(Modifier.fillMaxSize(), content = content)
    }
}

@Composable
private fun RecorderScreen(
    state: RecordingState,
    micDenied: Boolean,
    onToggle: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val capture = state.capture
    Column(
        Modifier
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("WhisperVi", style = MaterialTheme.typography.headlineMedium)
        Text(
            when {
                !state.running -> "Not recording"
                capture.muted -> "Muted by Android or another app"
                else -> "Listening. You can lock the screen."
            },
            style = MaterialTheme.typography.titleMedium,
        )

        val level = if (state.running) (capture.levelDb + 60f) / 60f else 0f
        LinearProgressIndicator(
            progress = { level.coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth().height(12.dp),
        )

        Button(onClick = onToggle, modifier = Modifier.fillMaxWidth().height(56.dp)) {
            Text(if (state.running) "Stop" else "Start")
        }

        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (micDenied) {
            Text("WhisperVi needs the microphone.", color = MaterialTheme.colorScheme.error)
            TextButton(onClick = onOpenSettings) { Text("Open app settings") }
        }

        if (capture.elapsedMs > 0) {
            Text("Recording check", style = MaterialTheme.typography.titleMedium)
            Stat("Time passed", clock(capture.elapsedMs))
            Stat("Audio received", clock(capture.audioMs))
            Stat("Captured", String.format(Locale.ROOT, "%.1f%%", capture.captureRatio * 100))
            Stat("Longest gap", "${capture.longestGapMs} ms")
            Stat("Time muted", clock(capture.mutedMs))
            Stat("Mic restarts", capture.restarts.toString())
        }
    }
}

@Composable
private fun Stat(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label)
        Text(value)
    }
}

private fun clock(ms: Long): String {
    val seconds = ms / 1000
    return String.format(
        Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60,
    )
}
