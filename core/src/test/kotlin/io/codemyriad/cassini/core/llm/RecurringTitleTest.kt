package io.codemyriad.cassini.core.llm

import io.codemyriad.cassini.core.format.Word
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory
import java.time.LocalDate

class RecurringTitleTest {
    private fun word(text: String, speaker: String = "a") = Word(speaker, 0, 100, text)

    @Test fun frequencyThenFirstOccurrenceAndDisjointSecond() {
        val words = "Cloud costs. cloud COSTS. cloud migration. Cloud migration. AI policy. AI policy. AI policy."
        assertEquals("AI policy · Cloud costs", RecurringTitle.topics(listOf(word(words))))
    }

    @Test fun conversationalBoundariesAndElision() {
        val text = "yeah actually allora grazie. budget and forecast. piano dell’energia solare. we’re okay. "
        assertEquals("energia solare", RecurringTitle.topics(listOf(word(text.repeat(3)))))
        assertNull(RecurringTitle.topics(listOf(word("costi, progetto. costi, progetto. budget budget budget"))))
    }

    @Test fun onlyAudibleWordsWithinOneTurn() {
        val turn = listOf(
            word("cloud"),
            word("migration", "b"),
            word("hidden topic", "noise"),
            Word("a", 1, 1, "fake topic"),
        )
        assertNull(RecurringTitle.topics(turn + turn, setOf("noise")))
        val phrase = listOf(word("cloud"), word("migration."))
        assertEquals("cloud migration", RecurringTitle.topics(phrase + phrase))
    }

    @Test fun noHistoryOrInventedDate() {
        val day = LocalDate.parse("2026-12-15")
        assertEquals("Sala Blu · 2026-12-15", RecurringTitle.fallback("  Sala \n Blu ", day))
        assertEquals("2026-12-15", RecurringTitle.fallback(" ", day))
        assertNull(RecurringTitle.fallback(null, null))
    }

    @Test fun longRecording() {
        val words = List(100_000) { word(if (it % 2 == 0) "Cloud" else "costs.") }
        val cpu = ManagementFactory.getThreadMXBean()
        val before = cpu.currentThreadCpuTime
        assertEquals("Cloud costs", RecurringTitle.topics(words))
        // Generous CI CPU budget for two linear scans. A pairwise comparison would need billions of steps.
        assertTrue(cpu.currentThreadCpuTime - before < 5_000_000_000L)
    }
}
