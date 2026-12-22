package com.phuockhanhle.whispervi.cli

import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem

/** Streams any audio or video file as 16 kHz mono. Everything but plain WAV needs ffmpeg. */
fun readAudio(file: File, chunk: Int, onChunk: (FloatArray) -> Unit) {
    val plain = runCatching {
        AudioSystem.getAudioInputStream(file).takeIf {
            val f = it.format
            f.encoding == AudioFormat.Encoding.PCM_SIGNED && f.sampleRate == 16_000f &&
                f.channels == 1 && f.sampleSizeInBits == 16 && !f.isBigEndian
        }
    }.getOrNull()
    if (plain != null) {
        plain.use { pump(it, chunk, onChunk) }
        return
    }
    val process = try {
        ProcessBuilder(
            "ffmpeg", "-nostdin", "-v", "error", "-i", file.path,
            "-vn", "-ac", "1", "-ar", "16000", "-f", "s16le", "-",
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    } catch (_: IOException) {
        throw IOException("This file needs ffmpeg. Install it, or use a 16 kHz mono 16-bit WAV.")
    }
    try {
        process.inputStream.use { pump(BufferedInputStream(it), chunk, onChunk) }
        if (process.waitFor() != 0) throw IOException("ffmpeg could not read ${file.name}")
    } finally {
        process.destroy()
    }
}

private fun pump(input: InputStream, chunk: Int, onChunk: (FloatArray) -> Unit) {
    while (true) {
        val bytes = input.readNBytes(chunk * 2)
        if (bytes.size < 2) return
        onChunk(FloatArray(bytes.size / 2) { i ->
            ((bytes[i * 2].toInt() and 0xff) or (bytes[i * 2 + 1].toInt() shl 8)) / 32768f
        })
    }
}
