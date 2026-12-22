package com.phuockhanhle.whispervi.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TextTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun splitsSentencesButNotTitlesOrDecimals() {
        assertEquals(listOf("Hello.", "How are you?", "Fine!"), splitSentences("Hello. How are you? Fine!"))
        assertEquals(listOf("M. Dupont est là.", "Il a 3.5 euros."), splitSentences("M. Dupont est là. Il a 3.5 euros."))
        assertEquals(emptyList<String>(), splitSentences("  "))
    }

    @Test
    fun unigramPicksTheBestScoringSplit() {
        val vocab = folder.newFile().apply {
            writeText("0\t\t<unk>\n1\t-1.0\t▁ab\n2\t-5.0\t▁a\n3\t-5.0\tb\n4\t-2.0\tc\n")
        }
        val t = Tokenizer(vocab, Tokenizer.Algorithm.UNIGRAM, 0)
        assertEquals(listOf(1, 4), t.encode("  abc "))
        assertEquals(listOf(1, 0, 4), t.encode("ab😀😀c"))
        assertEquals("ab c", t.decode(listOf(1)) + " " + t.decode(listOf(4)))
    }

    @Test
    fun sessionSurvivesAHalfWrittenLine() {
        val store = SessionStore(folder.root)
        store.create(Language.FRENCH, 1000).use {
            it.transcribed(PipelineEvent.Transcribed(0, 0, 900, "Bonjour\tà tous", 1))
            it.translated(PipelineEvent.Translated(0, "Xin chào", 1, 1))
        }
        File(folder.root, "1000/transcript.tsv").appendText("S\t1\t10")
        val session = store.read("1000")!!
        assertEquals(Language.FRENCH, session.language)
        assertEquals(listOf(TranscriptLine(0, 0, 900, "Bonjour à tous", "Xin chào")), session.lines)
        assertEquals("[0:00:00] Bonjour à tous\nXin chào\n", session.toText())
        assertTrue(session.matches("chào"))
        store.delete("1000")
        assertNull(store.read("1000"))
    }

    @Test
    fun emptySessionLeavesNothingBehind() {
        SessionStore(folder.root).create(Language.ENGLISH, 5).close()
        assertFalse(File(folder.root, "5").exists())
    }

    @Test
    fun wavHeaderMatchesItsContent() {
        val file = File(folder.root, "a.wav")
        WavWriter(file).use { it.write(ShortArray(1600) { 7 }, 1600) }
        javax.sound.sampled.AudioSystem.getAudioInputStream(file).use {
            assertEquals(1600, it.frameLength)
            assertEquals(16_000f, it.format.sampleRate, 0f)
        }
    }
}
