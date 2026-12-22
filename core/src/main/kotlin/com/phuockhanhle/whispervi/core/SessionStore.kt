package com.phuockhanhle.whispervi.core

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

data class TranscriptLine(
    val id: Int, val startMs: Long, val endMs: Long, val text: String, val translation: String? = null,
)

data class Session(
    val id: String, val language: Language, val startedAt: Long, val lines: List<TranscriptLine>,
    val audio: File? = null,
    /** The file name, for imported audio. */
    val title: String? = null,
) {
    val durationMs get() = lines.maxOfOrNull { it.endMs } ?: 0

    fun matches(query: String) = query.isBlank() || title?.contains(query, true) == true ||
        lines.any { it.text.contains(query, true) || it.translation?.contains(query, true) == true }

    fun toText(): String = lines.joinToString("\n\n") { line ->
        "[${clock(line.startMs)}] ${line.text}" + (line.translation?.let { "\n$it" } ?: "")
    } + "\n"
}

fun clock(ms: Long): String {
    val s = ms / 1000
    return "%d:%02d:%02d".format(java.util.Locale.ROOT, s / 3600, s / 60 % 60, s % 60)
}

/**
 * One folder per recording. Text is appended and flushed line by line, so a crash or
 * a flat battery loses at most the sentence being spoken.
 */
class SessionStore(private val root: File) {
    fun create(language: Language, startedAt: Long, title: String? = null): SessionWriter {
        val dir = File(root, startedAt.toString()).apply { mkdirs() }
        return SessionWriter(dir, language, startedAt, title)
    }

    fun list(): List<Session> =
        root.listFiles().orEmpty().sortedByDescending { it.name }.mapNotNull { read(it.name) }

    fun read(id: String): Session? {
        val dir = File(root, id)
        val file = File(dir, FILE)
        if (!file.isFile) return null
        var language: Language? = null
        var title: String? = null
        val lines = LinkedHashMap<Int, TranscriptLine>()
        // A crash can leave a half-written last line, so bad lines are skipped.
        file.forEachLine { raw ->
            val f = raw.split('\t')
            runCatching {
                when (f[0]) {
                    "M" -> {
                        language = Language.fromCode(f[1])
                        title = f.getOrNull(3)
                    }
                    "S" -> lines[f[1].toInt()] = TranscriptLine(f[1].toInt(), f[2].toLong(), f[3].toLong(), f[4])
                    "T" -> lines.computeIfPresent(f[1].toInt()) { _, l -> l.copy(translation = f[2]) }
                }
            }
        }
        return Session(
            id, language ?: return null, id.toLongOrNull() ?: return null,
            lines.values.toList(), File(dir, AUDIO).takeIf { it.isFile }, title,
        )
    }

    fun delete(id: String) {
        require(id.toLongOrNull() != null)
        File(root, id).deleteRecursively()
    }

    internal companion object {
        const val FILE = "transcript.tsv"
        const val AUDIO = "audio.wav"
    }
}

class SessionWriter(private val dir: File, language: Language, startedAt: Long, title: String?) : AutoCloseable {
    val id = startedAt.toString()
    private val out = FileOutputStream(File(dir, SessionStore.FILE), true)
    private var wrote = false

    init {
        line(*listOfNotNull("M", language.code, startedAt.toString(), title).toTypedArray())
    }

    @Synchronized
    fun transcribed(e: PipelineEvent.Transcribed) {
        wrote = true
        line("S", e.id.toString(), e.startMs.toString(), e.endMs.toString(), e.text)
    }

    @Synchronized
    fun translated(e: PipelineEvent.Translated) = line("T", e.id.toString(), e.text)

    fun openAudio() = WavWriter(File(dir, SessionStore.AUDIO))

    private fun line(vararg fields: String) {
        out.write((fields.joinToString("\t") { it.replace(Regex("[\t\r\n]+"), " ") } + "\n").toByteArray())
        out.flush()
    }

    /** Recordings with no speech and no audio are not worth keeping. */
    override fun close() {
        out.close()
        if (!wrote && !File(dir, SessionStore.AUDIO).exists()) dir.deleteRecursively()
    }
}

/** 16 kHz mono WAV. The header is refreshed as it grows, so a crash leaves a playable file. */
class WavWriter(file: File) : AutoCloseable {
    private val out = RandomAccessFile(file, "rw").apply { setLength(0) }
    private var bytes = 0L
    private var sinceHeader = 0

    init {
        header()
    }

    fun write(samples: FloatArray) {
        val data = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val value = (samples[i] * 32768f).toInt().coerceIn(-32768, 32767)
            data[i * 2] = value.toByte()
            data[i * 2 + 1] = (value shr 8).toByte()
        }
        out.write(data)
        bytes += data.size
        sinceHeader += samples.size
        if (sinceHeader >= SAMPLE_RATE * 5) header()
    }

    private fun header() {
        sinceHeader = 0
        val h = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt((36 + bytes).toInt()).put("WAVEfmt ".toByteArray())
        h.putInt(16).putShort(1).putShort(1).putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * 2).putShort(2).putShort(16)
        h.put("data".toByteArray()).putInt(bytes.toInt())
        out.seek(0)
        out.write(h.array())
        out.seek(44 + bytes)
    }

    override fun close() {
        header()
        out.close()
    }
}
