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
    private val prefix = config.sources[language]?.let { listOf(it) } ?: config.prefix
    private val tokenizer = Tokenizer(File(dir, "vocab.tsv"), config.algorithm, config.unk)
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

    fun encode(text: String): List<Int> = prefix + tokenizer.encode(text) + config.eos

    private fun sentence(text: String): String {
        val source = encode(text).let { if (it.size <= MAX_SOURCE) it else it.take(MAX_SOURCE - 1) + config.eos }
        if (source.size <= prefix.size + 1) return ""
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
            // Every start token but the last only fills the cache.
            config.start.dropLast(1).forEachIndexed { position, token ->
                past = step(cross, past, listOf(token), position, listOf(0))
            }
            var running = listOf(Beam(listOf(config.start.last()), 0f))
            var parents = listOf(0)
            var finished: Beam? = null
            var finishedCount = 0
            for (n in 0 until limit) {
                val result = step(cross, past, running.map { it.tokens.last() }, config.start.size - 1 + n, parents)
                past = result
                val scores = (result.get("logprobs").get() as OnnxTensor).floatBuffer
                val vocab = scores.remaining() / running.size
                val next = ArrayList<Beam>()
                val nextParents = ArrayList<Int>()
                for ((parent, token, score) in best(running, scores, vocab)) {
                    if (token == config.eos) {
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

    /** The 2 x beams best continuations, so enough remain if some of them end. */
    private fun best(running: List<Beam>, scores: FloatBuffer, vocab: Int): List<Candidate> {
        val size = beams * 2
        val top = ArrayList<Candidate>(size + 1)
        for (b in running.indices) {
            for (t in 0 until vocab) {
                if (t == config.pad) continue
                val score = running[b].score + scores.get(b * vocab + t)
                if (top.size == size && score <= top.last().score) continue
                var at = top.size
                while (at > 0 && top[at - 1].score < score) at--
                top.add(at, Candidate(b, t, score))
                if (top.size > size) top.removeAt(size)
            }
        }
        return top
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

class TranslatorConfig(
    val layers: Int, val heads: Int, val headDim: Int, val algorithm: Tokenizer.Algorithm,
    val unk: Int, val eos: Int, val pad: Int, val prefix: List<Int>, val start: List<Int>,
    /** Multilingual models need to be told the source language. */
    val sources: Map<Language, Int>,
) {
    companion object {
        /** The file is flat and written by our own exporter, so a JSON library is not needed. */
        fun parse(json: String): TranslatorConfig {
            fun find(key: String) = Regex("\"$key\"\\s*:\\s*(\\[[^]]*]|\"[^\"]*\"|-?\\d+)").find(json)?.groupValues?.get(1)
            fun raw(key: String) = find(key) ?: error("Translator config has no $key")
            fun int(key: String) = raw(key).toInt()
            fun list(key: String) = Regex("\\d+").findAll(raw(key)).map { it.value.toInt() }.toList()
            return TranslatorConfig(
                int("layers"), int("heads"), int("headDim"),
                if (raw("algorithm") == "\"bpe\"") Tokenizer.Algorithm.BPE else Tokenizer.Algorithm.UNIGRAM,
                int("unk"), int("eos"), int("pad"), list("prefix"), list("start"),
                Language.entries.mapNotNull { l -> find("source_${l.code}")?.let { l to it.toInt() } }.toMap(),
            )
        }
    }
}
