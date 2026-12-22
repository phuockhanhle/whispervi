package com.phuockhanhle.whispervi.cli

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

// sherpa-onnx has a Java API on desktop and a different Kotlin API on Android,
// so the app has its own copy of these two small adapters.

class SileroDetector(model: File) : SpeechDetector {
    private val vad = Vad(
        VadModelConfig.builder()
            .setSileroVadModelConfig(
                SileroVadModelConfig.builder()
                    .setModel(model.path)
                    .setThreshold(Tuning.VAD_THRESHOLD)
                    .setMinSilenceDuration(Tuning.MIN_SILENCE_S)
                    .setMinSpeechDuration(Tuning.MIN_SPEECH_S)
                    .setMaxSpeechDuration(Tuning.MAX_SPEECH_S)
                    .setWindowSize(Tuning.VAD_WINDOW)
                    .build(),
            )
            .setSampleRate(SAMPLE_RATE)
            .setNumThreads(1)
            .build(),
    )

    override val speaking get() = vad.isSpeechDetected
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
        OfflineRecognizerConfig.builder()
            .setOfflineModelConfig(
                OfflineModelConfig.builder()
                    .setTransducer(
                        OfflineTransducerModelConfig.builder()
                            .setEncoder(File(dir, "encoder.int8.onnx").path)
                            .setDecoder(File(dir, "decoder.int8.onnx").path)
                            .setJoiner(File(dir, "joiner.int8.onnx").path)
                            .build(),
                    )
                    .setTokens(File(dir, "tokens.txt").path)
                    .setModelType("nemo_transducer")
                    .setNumThreads(Tuning.ASR_THREADS)
                    .build(),
            )
            .setDecodingMethod("greedy_search")
            .build(),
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
