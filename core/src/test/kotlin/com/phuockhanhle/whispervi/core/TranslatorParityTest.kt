package com.phuockhanhle.whispervi.core

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Compares our tokenizer with the original on real sentences. Needs PARITY_DIR, made by
 * tools/export_translator.py --check, so it is skipped in ordinary builds.
 */
class TranslatorParityTest {
    @Test
    fun matchesTheOriginalModel() {
        val root = System.getenv("PARITY_DIR")
        assumeTrue(root != null)
        for (dir in File(root!!).listFiles()!!.filter { File(it, "check.tsv").exists() }) {
            OnnxTranslator(dir, Language.fromCode(File(dir, "language.txt").readText().trim())!!).use { translator ->
                val rows = File(dir, "check.tsv").readLines().map { it.split('\t') }
                val tokens = rows.count { translator.encode(it[0]).joinToString(" ") == it[1] }
                rows.filter { translator.encode(it[0]).joinToString(" ") != it[1] }.take(3).forEach {
                    println("TOKENS ${it[0]}\n  want ${it[1]}\n  got  ${translator.encode(it[0]).joinToString(" ")}")
                }
                var same = 0
                val began = System.nanoTime()
                rows.forEachIndexed { i, row ->
                    val got = translator.translate(row[0])
                    if (got == row[2]) same++
                    if (i < 8) println("SOURCE ${row[0]}\n  original ${row[2]}\n  ours     $got")
                }
                val ms = (System.nanoTime() - began) / 1_000_000 / rows.size
                println("PARITY ${dir.name}: tokens $tokens/${rows.size}, same translation $same/${rows.size}, $ms ms each")
                assertTrue("tokenizer differs too often", tokens >= rows.size * 0.95)
            }
        }
    }
}
