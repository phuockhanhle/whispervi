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
    fun joinsTheBestScoringPiecesFirst() {
        val source = folder.newFile().apply {
            writeText("\t\n-9\t▁\n-9\ta\n-9\tb\n-9\tc\n-1\tab\n-2\t▁a\n-3\t▁ab\n")
        }
        val target = folder.newFile().apply { writeText("\n▁xin\n▁ch\nào\n") }
        val t = Tokenizer(source, target, 0)
        assertEquals(listOf(7, 4), t.encode("  abc "))
        assertEquals(listOf(7, 0, 4), t.encode("ab😀😀c"))
        assertEquals("xin chào", t.decode(listOf(1, 2, 3)))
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
    fun importedSessionKeepsItsFileName() {
        val store = SessionStore(folder.root)
        store.create(Language.ENGLISH, 7, "talk.mp3").use {
            it.transcribed(PipelineEvent.Transcribed(0, 0, 900, "Hello", 1))
        }
        val session = store.read("7")!!
        assertEquals("talk.mp3", session.title)
        assertTrue(session.matches("TALK"))
    }

    @Test
    fun emptySessionLeavesNothingBehind() {
        SessionStore(folder.root).create(Language.ENGLISH, 5).close()
        assertFalse(File(folder.root, "5").exists())
    }

    @Test
    fun wavHeaderMatchesItsContent() {
        val file = File(folder.root, "a.wav")
        WavWriter(file).use { it.write(FloatArray(1600) { 0.1f }) }
        javax.sound.sampled.AudioSystem.getAudioInputStream(file).use {
            assertEquals(1600, it.frameLength)
            assertEquals(16_000f, it.format.sampleRate, 0f)
        }
    }
}
