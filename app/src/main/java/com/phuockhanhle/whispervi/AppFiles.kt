package com.phuockhanhle.whispervi

import android.content.Context
import com.phuockhanhle.whispervi.core.Language
import com.phuockhanhle.whispervi.core.Models
import com.phuockhanhle.whispervi.core.OnnxTranslator
import com.phuockhanhle.whispervi.core.Pipeline
import com.phuockhanhle.whispervi.core.SessionStore
import java.io.File

fun models(context: Context) = Models(File(context.noBackupFilesDir, "models"))

fun sessions(context: Context) = SessionStore(File(context.filesDir, "sessions"))

fun loadEngines(models: Models, language: Language): Pipeline.Engines {
    val detector = SileroDetector(models.vad)
    val transcriber = ParakeetTranscriber(models.speech)
    return Pipeline.Engines(detector, transcriber, OnnxTranslator(models.translator, language)).warmUp()
}

class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var language: Language
        get() = Language.fromCode(prefs.getString("language", null)) ?: Language.ENGLISH
        set(value) = prefs.edit().putString("language", value.code).apply()

    var keepAudio: Boolean
        get() = prefs.getBoolean("keepAudio", false)
        set(value) = prefs.edit().putBoolean("keepAudio", value).apply()
}
