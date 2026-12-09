package io.codemyriad.cassini.core.search

import io.codemyriad.cassini.core.format.Word
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory

/** The D119 `turn-1` rules beyond the shared cases (ported from cassini-ux `test_semantic_search.py`) and scaling. */
class PassageChunkerTest {
    private fun word(text: String, i: Int, speaker: String = "A") = Word(speaker, i.toLong(), i + 1L, text)

    @Test fun wordLimitAndOriginalIndicesOnAnElevenHourTranscript() {
        val words = List(100_000) { word("word", it) }
        val result = PassageChunker.chunk(words) { text -> 10 + text.count { it == ' ' } }
        assertEquals(List(833) { 120 } + 40, result.map { it.positions.size })
        assertEquals(words.indices.toList(), result.flatMap { it.positions })
        assertEquals(result.indices.toList(), result.map { it.ordinal })
    }

    @Test fun sentenceBoundaryOnOverflowAndEmptyTurnBarrier() {
        val items = listOf("one", "two。", "three", "four", "five").mapIndexed { i, w -> word(w, i) } +
            listOf(word(" ", 5, "B"), word("six", 6))
        val result = PassageChunker.chunk(items) { text -> 510 + text.count { it == ' ' } }
        assertEquals(listOf("one two。", "three four five", "six"), result.map { it.text })
        assertEquals(listOf(listOf(0), listOf(0), listOf(6)), result.map { it.turns })
    }

    @Test fun wordAndTokenLimitsAreInclusive() {
        val items = List(121) { word("w", it) }
        for ((overhead, size) in listOf(392 to 120, 393 to 119)) {
            val result = PassageChunker.chunk(items) { text -> overhead + text.split(' ').size }
            assertEquals(listOf(size, 121 - size), result.map { it.positions.size })
        }
    }

    @Test fun onlyTranscriptWordsAreIndexedAndAttributedToTheirOriginalSpeaker() {
        // An inline reply (chip) is its own turn; the returning speaker starts another (BUG-CLASSES #9).
        val items = listOf(word("so", 0), word("right", 1, "B"), word("anyway", 2), word("\t", 3), word("end.", 4))
        val result = PassageChunker.chunk(items, PassageTokens.WORDS_ONLY)
        assertEquals(listOf("so", "right", "anyway end."), result.map { it.text })
        assertEquals(listOf("A", "B", "A"), result.map { it.speaker })
        assertEquals(listOf(listOf(0), listOf(1), listOf(2, 4)), result.map { it.positions })
        assertTrue(result.none { it.text.contains("(") })
    }

    @Test fun pauseOfExactlyTwoSecondsStaysInTheGroup() {
        val items = listOf(Word("A", 0, 10, "a"), Word("A", 2010, 2020, "b"), Word("A", 4021, 4030, "c"))
        val result = PassageChunker.chunk(items, PassageTokens.WORDS_ONLY)
        assertEquals(listOf("a b", "c"), result.map { it.text })
        assertEquals(listOf(0L to 2020L, 4021L to 4030L), result.map { it.startMs to it.endMs })
    }

    @Test fun zeroDurationWordsAndAttachedPunctuationAreRetained() {
        val items = listOf(Word("A", 5, 5, "Well,"), Word("A", 5, 5, ""), Word("A", 6, 9, "yes!"))
        val result = PassageChunker.chunk(items, PassageTokens.WORDS_ONLY).single()
        assertEquals("Well, yes!", result.text)
        assertEquals(listOf(0, 2), result.positions)
        assertTrue(result.dense)
    }

    @Test fun emptyAndNullBodiesHaveNoPassages() {
        assertTrue(PassageChunker.chunk(null, PassageTokens.WORDS_ONLY).isEmpty())
        assertTrue(PassageChunker.chunk(emptyList(), PassageTokens.WORDS_ONLY).isEmpty())
        assertTrue(PassageChunker.chunk(listOf(word("  ", 0)), PassageTokens.WORDS_ONLY).isEmpty())
    }

    @Test fun invalidEmbeddingsHaveNoCodes() {
        assertNull(EmbeddingRecipe.quantize(FloatArray(256) { 1f }))
        assertNull(EmbeddingRecipe.quantize(FloatArray(768) { if (it == 767) Float.NaN else 1f }))
        assertNull(EmbeddingRecipe.quantize(FloatArray(768) { Float.POSITIVE_INFINITY }))
        assertNull(EmbeddingRecipe.quantize(FloatArray(768) { if (it < 256) 0f else 1f }))
    }

    @Test fun quantizationRoundsHalvesAwayFromZero() {
        val output = FloatArray(768).also {
            it[0] = 254f
            it[1] = -1f // -0.5 before rounding
            it[2] = 3f // 1.5
        }
        val codes = EmbeddingRecipe.quantize(output)!!
        assertEquals(listOf<Byte>(127, -1, 2), codes.take(3))
        assertFalse(codes.drop(3).any { it.toInt() != 0 })
    }

    @Test fun queryAndPassagePromptsAreExact() {
        assertEquals("task: search result | query: budget", EmbeddingRecipe.queryPrompt(" \tbudget\n"))
        assertNull(EmbeddingRecipe.queryPrompt(" \t"))
        assertEquals("title: none | text: hello", EmbeddingRecipe.passagePrompt("hello"))
        val ids = EmbeddingRecipe.inputIds({ longArrayOf(7, 8) }, "x")!!
        assertEquals(listOf(2L, 7L, 8L, 1L), ids.toList())
        assertNull(EmbeddingRecipe.inputIds({ LongArray(511) }, "x"))
        assertEquals(512, EmbeddingRecipe.inputIds({ LongArray(510) }, "x")!!.size)
    }

    // This timeout only stops a hung test; CPU work and its scaling are the criteria (D88, BUG-CLASSES #1).
    @Test(timeout = 300_000)
    fun chunkingAndFusionScaleLinearly() {
        val clock = ManagementFactory.getThreadMXBean()
        assertTrue(clock.isCurrentThreadCpuTimeSupported)
        val wasEnabled = clock.isThreadCpuTimeEnabled
        if (!wasEnabled) clock.isThreadCpuTimeEnabled = true
        try {
            fun items(n: Int) = List(n) { i ->
                Word("S${(i / 37) % 4}", i * 300L, i * 300L + 250, if (i % 17 == 16) "end." else "word$i")
            }
            val tokens = PassageTokens { text -> 12 + text.length / 4 }
            fun work(n: Int): Long {
                val began = clock.currentThreadCpuTime
                val passages = PassageChunker.chunk(items(n), tokens)
                val scored = passages.map {
                    val id = PassageId("r${it.ordinal % 50}", it.ordinal)
                    ScoredPassage(id, it.speaker, it.ordinal % 13.0, -it.ordinal / 7.0)
                }
                HybridSearch.fuse(scored)
                return clock.currentThreadCpuTime - began
            }
            work(20_000)
            val half = List(3) { work(50_000) }.sorted()[1]
            val full = List(3) { work(100_000) }.sorted()[1]
            val growth = full.toDouble() / half
            println("turn-1 chunk + fuse CPU ns: half=$half full=$full; 2N/N=$growth")
            if (System.getenv("CASSINI_PERF_GATE") == "1") assertTrue("CPU grows $growth times", growth < 3.5)
        } finally {
            if (!wasEnabled) clock.isThreadCpuTimeEnabled = false
        }
    }
}
