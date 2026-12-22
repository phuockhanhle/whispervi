package com.phuockhanhle.whispervi.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer

/** Beam search over the two graphs written by tools/export_translator.py. */
class OnnxTranslator(
    dir: File,
    language: Language,
    threads: Int = Tuning.TRANSLATION_THREADS,
    private val beams: Int = Tuning.BEAMS,
) : Translator {
    private val config = TranslatorConfig.parse(File(dir, "config.json").readText())
    private val sourceLanguage = config.sources.getValue(language)
    private val tokenizer = Tokenizer(File(dir, "source.tsv"), File(dir, "target.txt"), config.unk)
    private val env = OrtEnvironment.getEnvironment()
    private val encoder: OrtSession
    private val decoder: OrtSession
    private val names: List<String>

    init {
        val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(threads)
            // Input sizes change constantly, so a growing arena only wastes memory.
            setCPUArenaAllocator(false)
        }
        encoder = env.createSession(File(dir, "encoder.int8.onnx").path, options)
        decoder = env.createSession(File(dir, "decoder.int8.onnx").path, options)
        names = (0 until config.layers).flatMap { listOf("k_$it", "v_$it") }
    }

    override fun translate(text: String): String =
        splitSentences(text).joinToString(" ") { sentence(it) }.trim()

    fun encode(text: String): List<Int> = listOf(sourceLanguage) + tokenizer.encode(text) + config.sourceEos

    private fun sentence(text: String): String {
        val source = encode(text).let { if (it.size <= MAX_SOURCE) it else it.take(MAX_SOURCE - 1) + config.sourceEos }
        if (source.size <= 2) return ""
        longs(source.map { it.toLong() }, 1, source.size.toLong()).use { input ->
            encoder.run(mapOf("input_ids" to input)).use { cross ->
                val fixed = names.associate { "cross_$it" to cross.get("cross_$it").get() as OnnxTensor }
                return tokenizer.decode(search(fixed, minOf(MAX_TARGET, source.size * 2 + 20)))
            }
        }
    }

    private class Beam(val tokens: List<Int>, val score: Float)

    private fun search(cross: Map<String, OnnxTensor>, limit: Int): List<Int> {
        var past: OrtSession.Result? = null
        try {
            // NLLB starts from the end mark, then is told which language to write.
            past = step(cross, null, listOf(config.targetEos), 0, listOf(0))
            var running = listOf(Beam(listOf(config.targetStart), 0f))
            var parents = listOf(0)
            var finished: Beam? = null
            var finishedCount = 0
            for (n in 0 until limit) {
                val result = step(cross, past, running.map { it.tokens.last() }, n + 1, parents)
                past = result
                val scores = (result.get("best").get() as OnnxTensor).floatBuffer
                val tokens = (result.get("tokens").get() as OnnxTensor).longBuffer
                val next = ArrayList<Beam>()
                val nextParents = ArrayList<Int>()
                for ((parent, token, score) in rank(running, scores, tokens)) {
                    if (token == config.targetEos) {
                        // Length-normalised, or short outputs would always win.
                        val normalised = score / (n + 1)
                        finishedCount++
                        if (finished == null || normalised > finished!!.score) {
                            finished = Beam(running[parent].tokens, normalised)
                        }
                    } else if (next.size < beams) {
                        next += Beam(running[parent].tokens + token, score)
                        nextParents += parent
                    }
                    if (next.size == beams) break
                }
                running = next
                parents = nextParents
                if (running.isEmpty() || finishedCount >= beams) break
            }
            return (finished ?: running.maxBy { it.score }).tokens.drop(1)
        } finally {
            past?.close()
        }
    }

    private data class Candidate(val parent: Int, val token: Int, val score: Float)

    /** The model already returns the best few tokens per beam. This merges the beams. */
    private fun rank(running: List<Beam>, scores: FloatBuffer, tokens: LongBuffer): List<Candidate> {
        val each = scores.remaining() / running.size
        return List(scores.remaining()) { i ->
            Candidate(i / each, tokens.get(i).toInt(), running[i / each].score + scores.get(i))
        }.sortedByDescending { it.score }
    }

    /** Runs one step and frees the previous cache. */
    private fun step(
        cross: Map<String, OnnxTensor>,
        past: OrtSession.Result?,
        tokens: List<Int>,
        position: Int,
        parents: List<Int>,
    ): OrtSession.Result {
        val own = HashMap<String, OnnxTensor>()
        try {
            own["token"] = longs(tokens.map { it.toLong() }, tokens.size.toLong(), 1)
            own["position"] = longs(listOf(position.toLong()), 1)
            own["beam_idx"] = longs(parents.map { it.toLong() }, parents.size.toLong())
            val cache = if (past == null) {
                val shape = longArrayOf(1, config.heads.toLong(), 0, config.headDim.toLong())
                names.forEach { own["past_$it"] = OnnxTensor.createTensor(env, FloatBuffer.allocate(0), shape) }
                emptyMap()
            } else {
                names.associate { "past_$it" to past.get("present_$it").get() as OnnxTensor }
            }
            return decoder.run(own + cross + cache)
        } finally {
            own.values.forEach { it.close() }
            past?.close()
        }
    }

    private fun longs(values: List<Long>, vararg shape: Long): OnnxTensor =
        OnnxTensor.createTensor(env, LongBuffer.wrap(values.toLongArray()), shape)

    override fun close() {
        encoder.close()
        decoder.close()
    }

    private companion object {
        const val MAX_SOURCE = 200
        const val MAX_TARGET = 250
    }
}

private class TranslatorConfig(
    val layers: Int, val heads: Int, val headDim: Int, val unk: Int,
    val sourceEos: Int, val targetEos: Int, val targetStart: Int, val sources: Map<Language, Int>,
) {
    companion object {
        /** The file is flat and written by our own exporter, so a JSON library is not needed. */
        fun parse(json: String): TranslatorConfig {
            fun int(key: String) = Regex("\"$key\"\\s*:\\s*(\\d+)").find(json)?.groupValues?.get(1)?.toInt()
                ?: error("Translator config has no $key")
            return TranslatorConfig(
                int("layers"), int("heads"), int("headDim"), int("unk"),
                int("sourceEos"), int("targetEos"), int("targetStart"),
                Language.entries.associateWith { int("source_${it.code}") },
            )
        }
    }
}
