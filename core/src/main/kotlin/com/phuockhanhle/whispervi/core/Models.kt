package com.phuockhanhle.whispervi.core

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

class ModelFile(val path: String, val url: String, val size: Long, val sha256: String)

/** The model files listed in models.tsv: where they live and how to fetch them. */
class Models(val dir: File, private val files: List<ModelFile> = bundledList()) {
    val vad get() = File(dir, "vad/silero_vad.onnx")
    val speech get() = File(dir, "parakeet")
    fun translator(language: Language): File = File(dir, "${language.code}-vi")

    /** Files needed for these languages that are not here yet. */
    fun missing(languages: Collection<Language>): List<ModelFile> {
        val folders = languages.map { "${it.code}-vi/" }
        return files.filter { f ->
            val translator = f.path.substringBefore('/').endsWith("-vi")
            (!translator || folders.any { f.path.startsWith(it) }) && File(dir, f.path).length() != f.size
        }
    }

    /** Resumes interrupted downloads. A file only gets its real name once its checksum matches. */
    fun download(needed: List<ModelFile>, cancelled: () -> Boolean = { false }, onProgress: (Long, Long) -> Unit) {
        val total = needed.sumOf { it.size }
        var done = 0L
        for (file in needed) {
            val target = File(dir, file.path)
            val part = File(dir, file.path + ".part")
            target.parentFile.mkdirs()
            if (part.length() > file.size) part.delete()
            fetch(file, part, cancelled) { onProgress(done + it, total) }
            if (sha256(part) != file.sha256) {
                part.delete()
                throw IOException("${file.path} was damaged during download. Please try again.")
            }
            target.delete()
            if (!part.renameTo(target)) throw IOException("Could not save ${file.path}")
            done += file.size
        }
    }

    private fun fetch(file: ModelFile, part: File, cancelled: () -> Boolean, onProgress: (Long) -> Unit) {
        var have = part.length()
        if (have == file.size) return
        val connection = URL(file.url).openConnection() as HttpURLConnection
        connection.connectTimeout = 20_000
        connection.readTimeout = 30_000
        if (have > 0) connection.setRequestProperty("Range", "bytes=$have-")
        try {
            val resumed = connection.responseCode == HttpURLConnection.HTTP_PARTIAL
            if (!resumed && connection.responseCode != HttpURLConnection.HTTP_OK) {
                throw IOException("Download failed (HTTP ${connection.responseCode})")
            }
            if (!resumed) have = 0
            connection.inputStream.use { input ->
                FileOutputStream(part, resumed).use { output ->
                    val buffer = ByteArray(1 shl 16)
                    while (true) {
                        if (cancelled()) throw IOException("Download paused")
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        have += n
                        onProgress(have)
                    }
                }
            }
            if (have != file.size) throw IOException("The connection was lost. Try again to continue.")
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        fun bundledList(): List<ModelFile> =
            Models::class.java.getResourceAsStream("/models.tsv")!!.bufferedReader().readLines()
                .filter { it.isNotBlank() && !it.startsWith("#") }
                .map { line -> line.split('\t').let { ModelFile(it[0], it[1], it[2].toLong(), it[3]) } }

        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
