package com.phuockhanhle.whispervi.core

import java.io.File
import java.text.Normalizer

/** Reads the vocabulary written by tools/export_translator.py and mimics SentencePiece. */
class Tokenizer(vocab: File, private val algorithm: Algorithm, private val unknownId: Int) {
    enum class Algorithm { UNIGRAM, BPE }

    private val pieces = ArrayList<String>()
    private val ids = HashMap<String, Int>()
    private val scores = HashMap<String, Float>()
    private val longest: Int
    private val unknownScore: Float

    init {
        vocab.forEachLine { line ->
            val (id, score, piece) = line.split('\t', limit = 3)
            check(id.toInt() == pieces.size) { "Vocabulary is out of order at $id" }
            pieces += piece
            if (score.isNotEmpty()) {
                ids[piece] = id.toInt()
                scores[piece] = score.toFloat()
            }
        }
        longest = scores.keys.maxOf { it.length }
        unknownScore = scores.values.min() - 10f
    }

    fun encode(text: String): List<Int> {
        val clean = Normalizer.normalize(text, Normalizer.Form.NFKC).trim().replace(SPACES, " ")
        if (clean.isEmpty()) return emptyList()
        val marked = (" $clean").replace(' ', SPACE)
        val split = if (algorithm == Algorithm.UNIGRAM) unigram(marked) else bpe(marked)
        val out = ArrayList<Int>()
        for (piece in split) {
            val id = ids[piece] ?: unknownId
            // SentencePiece reports a run of unknown characters once.
            if (id != unknownId || out.lastOrNull() != unknownId) out += id
        }
        return out
    }

    fun decode(tokens: List<Int>): String =
        tokens.joinToString("") { pieces.getOrElse(it) { "" } }
            .replace(SPACE, ' ').replace(SPACES, " ").trim()

    /** Viterbi search for the most likely split. */
    private fun unigram(text: String): List<String> {
        val best = FloatArray(text.length + 1) { Float.NEGATIVE_INFINITY }
        val from = IntArray(text.length + 1)
        best[0] = 0f
        for (start in text.indices) {
            if (best[start] == Float.NEGATIVE_INFINITY) continue
            val single = start + Character.charCount(text.codePointAt(start))
            for (end in start + 1..minOf(text.length, start + longest)) {
                val score = scores[text.substring(start, end)]
                    ?: if (end == single) unknownScore else continue
                if (best[start] + score > best[end]) {
                    best[end] = best[start] + score
                    from[end] = start
                }
            }
        }
        val out = ArrayList<String>()
        var end = text.length
        while (end > 0) {
            out += text.substring(from[end], end)
            end = from[end]
        }
        return out.asReversed()
    }

    /** Repeatedly joins the best-scoring neighbours. */
    private fun bpe(text: String): List<String> {
        val parts = ArrayList<String>()
        var i = 0
        while (i < text.length) {
            val next = i + Character.charCount(text.codePointAt(i))
            parts += text.substring(i, next)
            i = next
        }
        while (true) {
            var at = -1
            var top = Float.NEGATIVE_INFINITY
            for (j in 0 until parts.size - 1) {
                val score = scores[parts[j] + parts[j + 1]] ?: continue
                if (score > top) {
                    top = score
                    at = j
                }
            }
            if (at < 0) return parts
            parts[at] = parts[at] + parts.removeAt(at + 1)
        }
    }

    private companion object {
        const val SPACE = '\u2581'
        val SPACES = Regex("\\s+")
    }
}
