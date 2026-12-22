package com.phuockhanhle.whispervi

import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import com.phuockhanhle.whispervi.core.SAMPLE_RATE
import com.phuockhanhle.whispervi.core.Speech
import com.phuockhanhle.whispervi.core.SpeechDetector
import com.phuockhanhle.whispervi.core.Transcriber
import com.phuockhanhle.whispervi.core.Tuning
import java.io.File

// The CLI has its own copy of these adapters, because sherpa-onnx has a different
// API on desktop.

class SileroDetector(model: File) : SpeechDetector {
    private val vad = Vad(
        config = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = model.path,
                threshold = Tuning.VAD_THRESHOLD,
                minSilenceDuration = Tuning.MIN_SILENCE_S,
                minSpeechDuration = Tuning.MIN_SPEECH_S,
                windowSize = Tuning.VAD_WINDOW,
                maxSpeechDuration = Tuning.MAX_SPEECH_S,
            ),
            sampleRate = SAMPLE_RATE,
            numThreads = 1,
        ),
    )

    override val speaking get() = vad.isSpeechDetected()
    override fun accept(samples: FloatArray) = vad.acceptWaveform(samples)
    override fun flush() = vad.flush()
    override fun close() = vad.release()

    override fun drain(): List<Speech> = buildList {
        while (!vad.empty()) {
            val s = vad.front()
            add(Speech(s.start, s.samples))
            vad.pop()
        }
    }
}

class ParakeetTranscriber(dir: File) : Transcriber {
    private val recognizer = OfflineRecognizer(
        config = OfflineRecognizerConfig(
            modelConfig = OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = File(dir, "encoder.int8.onnx").path,
                    decoder = File(dir, "decoder.int8.onnx").path,
                    joiner = File(dir, "joiner.int8.onnx").path,
                ),
                tokens = File(dir, "tokens.txt").path,
                modelType = "nemo_transducer",
                numThreads = Tuning.ASR_THREADS,
            ),
        ),
    )

    override fun transcribe(samples: FloatArray): String {
        val stream = recognizer.createStream()
        try {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            recognizer.decode(stream)
            return recognizer.getResult(stream).text
        } finally {
            stream.release()
        }
    }

    override fun close() = recognizer.release()
}
