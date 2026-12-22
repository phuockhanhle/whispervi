package com.phuockhanhle.whispervi

import android.net.Uri
import com.phuockhanhle.whispervi.core.Language
import com.phuockhanhle.whispervi.core.TranscriptLine

/** Something the user can ask [WorkService] to do. Only one runs at a time. */
sealed interface Request {
    data class Listen(val language: Language, val keepAudio: Boolean) : Request
    data class Import(val language: Language, val uri: Uri, val name: String) : Request
    data class SelfTest(val durationMs: Long) : Request
}

enum class Phase { IDLE, LOADING, RUNNING, FINISHING }

data class WorkState(
    val request: Request? = null,
    val phase: Phase = Phase.IDLE,
    val capture: CaptureSnapshot = CaptureSnapshot(),
    val lines: List<TranscriptLine> = emptyList(),
    val partial: String = "",
    val latenciesMs: List<Long> = emptyList(),
    val backlogMs: Long = 0,
    val droppedMs: Long = 0,
    val peakMemoryMb: Int = 0,
    /** From 0 to 1, or null when the end is not known. */
    val progress: Float? = null,
    val error: String? = null,
    /** The finished self-test report, ready to share. */
    val report: String? = null,
) {
    val active get() = phase != Phase.IDLE
}

/** A running [Request]. It reports through [Host] from any thread. */
interface Work {
    fun start()
    /** Finishes what has been received so far, then calls [Host.done]. Returns at once. */
    fun stop()

    interface Host {
        fun update(change: WorkState.() -> WorkState)
        fun done()
    }
}
