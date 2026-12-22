package com.phuockhanhle.whispervi.core

/** A stretch of speech. [startSample] counts from the start of the recording. */
class Speech(val startSample: Long, val samples: FloatArray) {
    val endSample get() = startSample + samples.size
}

/** Finds speech in a stream of 16 kHz audio. */
interface SpeechDetector : AutoCloseable {
    val speaking: Boolean
    fun accept(samples: FloatArray)
    /** Finished stretches since the last call. */
    fun drain(): List<Speech>
    /** Ends any speech still in progress, so [drain] returns it. */
    fun flush()
}

interface Transcriber : AutoCloseable {
    fun transcribe(samples: FloatArray): String
}

interface Translator : AutoCloseable {
    fun translate(text: String): String
}

/** Shared by the app and the CLI so both cut speech at the same places. */
object Tuning {
    const val VAD_THRESHOLD = 0.5f
    const val MIN_SILENCE_S = 0.5f
    const val MIN_SPEECH_S = 0.25f
    /** Long speech is cut here, otherwise the translation would never arrive. */
    const val MAX_SPEECH_S = 10f
    const val VAD_WINDOW = 512
    /** Four of the S25's eight cores. More would slow down the rest of the phone. */
    val THREADS = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
    const val BEAMS = 4
}
