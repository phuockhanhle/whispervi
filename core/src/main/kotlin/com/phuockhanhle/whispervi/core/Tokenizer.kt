package com.phuockhanhle.whispervi.core

import java.io.File
import java.text.Normalizer

/** Splits text like SentencePiece, using the files written by tools/export_translator.py. */
class Tokenizer(source: File, target: File, private val unknownId: Int) {
    private class Piece(val id: Int, val score: Float)

    private val pieces = HashMap<String, Piece>()
    private val output = target.readLines()

    init {
        source.useLines { lines ->
            lines.forEachIndexed { id, line ->
                val (score, piece) = line.split('\t', limit = 2)
                if (score.isNotEmpty()) pieces[piece] = Piece(id, score.toFloat())
            }
        }
    }

    fun encode(text: String): List<Int> {
        val clean = Normalizer.normalize(text, Normalizer.Form.NFKC).trim().replace(SPACES, " ")
        if (clean.isEmpty()) return emptyList()
        val out = ArrayList<Int>()
        for (piece in split((" $clean").replace(' ', SPACE))) {
            val id = pieces[piece]?.id ?: unknownId
            // SentencePiece reports a run of unknown characters once.
            if (id != unknownId || out.lastOrNull() != unknownId) out += id
        }
        return out
    }

    fun decode(tokens: List<Int>): String =
        tokens.joinToString("") { output[it] }.replace(SPACE, ' ').replace(SPACES, " ").trim()

    /** Repeatedly joins the best-scoring neighbours. */
    private fun split(text: String): List<String> {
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
                val score = pieces[parts[j] + parts[j + 1]]?.score ?: continue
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
