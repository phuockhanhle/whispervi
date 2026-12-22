package com.phuockhanhle.whispervi.cli

import com.phuockhanhle.whispervi.core.Resampler
import com.phuockhanhle.whispervi.core.SAMPLE_RATE
import com.phuockhanhle.whispervi.core.pcm16ToFloat
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem

/** Streams any audio or video file as 16 kHz mono. Everything but 16-bit WAV needs ffmpeg. */
fun readAudio(file: File, chunk: Int, onChunk: (FloatArray) -> Unit) {
    val wav = runCatching {
        AudioSystem.getAudioInputStream(file).takeIf {
            val f = it.format
            f.encoding == AudioFormat.Encoding.PCM_SIGNED && f.sampleSizeInBits == 16 && !f.isBigEndian
        }
    }.getOrNull()
    if (wav != null) {
        val resampler = Resampler(wav.format.sampleRate.toInt(), wav.format.channels)
        val frames = (chunk * wav.format.sampleRate / SAMPLE_RATE).toInt()
        wav.use { pump(it, frames * wav.format.channels) { s -> onChunk(resampler.accept(s)) } }
        onChunk(resampler.finish())
        return
    }
    val process = try {
        ProcessBuilder(
            "ffmpeg", "-nostdin", "-v", "error", "-i", file.path,
            "-vn", "-ac", "1", "-ar", "16000", "-f", "s16le", "-",
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    } catch (_: IOException) {
        throw IOException("This file needs ffmpeg. Install it, or use a 16-bit WAV.")
    }
    try {
        process.inputStream.use { pump(BufferedInputStream(it), chunk, onChunk) }
        if (process.waitFor() != 0) throw IOException("ffmpeg could not read ${file.name}")
    } finally {
        process.destroy()
    }
}

private fun pump(input: InputStream, samples: Int, onSamples: (FloatArray) -> Unit) {
    while (true) {
        val bytes = input.readNBytes(samples * 2)
        if (bytes.size < 2) return
        onSamples(pcm16ToFloat(bytes))
    }
}
