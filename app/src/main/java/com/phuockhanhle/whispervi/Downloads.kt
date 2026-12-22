package com.phuockhanhle.whispervi

import android.content.Context
import com.phuockhanhle.whispervi.core.Language
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import kotlin.concurrent.thread

data class DownloadState(val running: Boolean = false, val done: Long = 0, val total: Long = 0, val error: String? = null)

/** One model download at a time. It resumes where it stopped, even after the app is closed. */
object Downloads {
    private val mutableState = MutableStateFlow(DownloadState())
    val state: StateFlow<DownloadState> = mutableState.asStateFlow()
    @Volatile private var cancelled = false

    fun start(context: Context, languages: List<Language>) {
        if (mutableState.value.running) return
        cancelled = false
        mutableState.value = DownloadState(running = true)
        val models = models(context.applicationContext)
        thread(name = "download") {
            mutableState.value = try {
                var shown = -1L
                models.download(models.missing(languages), { cancelled }) { done, total ->
                    if (done / 1_000_000 != shown) {
                        shown = done / 1_000_000
                        mutableState.value = DownloadState(true, done, total)
                    }
                }
                DownloadState()
            } catch (e: IOException) {
                DownloadState(error = if (cancelled) null else e.message ?: "Download failed. Check your connection.")
            }
        }
    }

    fun pause() {
        cancelled = true
    }
}
