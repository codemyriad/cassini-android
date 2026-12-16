package io.codemyriad.cassini.core.llm

import io.codemyriad.cassini.core.format.Word
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory
import java.time.LocalDate
import java.util.Locale

class RecurringTitleTest {
    private fun word(text: String, speaker: String = "a") = Word(speaker, 0, 100, text)

    @Test fun frequencyThenFirstOccurrenceAndDisjointSecond() {
        val words = "Cloud costs. cloud COSTS. cloud migration. Cloud migration. AI policy. AI policy. AI policy."
        assertEquals("AI policy · Cloud costs", RecurringTitle.topics(listOf(word(words)), "en"))
    }

    @Test fun conversationalBoundariesAndElision() {
        val text = "yeah actually allora grazie. budget and forecast. piano dell’energia solare. we’re okay. "
        assertEquals("energia solare", RecurringTitle.topics(listOf(word(text.repeat(3))), "it"))
        assertNull(RecurringTitle.topics(listOf(word("costi, progetto. costi, progetto. budget budget budget")), "it"))
    }

    @Test fun onlyAudibleWordsWithinOneTurn() {
        val turn = listOf(
            word("cloud"),
            word("migration", "b"),
            word("hidden topic", "noise"),
            Word("a", 1, 1, "fake topic"),
        )
        assertNull(RecurringTitle.topics(turn + turn, "en", setOf("noise")))
        val phrase = listOf(word("cloud"), word("migration."))
        assertEquals("cloud migration", RecurringTitle.topics(phrase + phrase, "en"))
    }

    @Test fun explicitPrimaryLanguageOverridesStopWordEvidence() {
        val phrase = listOf(word("Solar panels. Solar panels."))
        for (tag in listOf("en-GB", "it-IT", " IT_it ")) {
            assertEquals(tag, "Solar panels", RecurringTitle.topics(phrase, tag))
        }
        for (tag in listOf("de", "fr", "es", "de_DE")) {
            assertNull(tag, RecurringTitle.topics(phrase + word("the and of we are"), tag))
        }
    }

    @Test fun unknownLanguageCountsSpokenWordsBeforeFiltering() {
        val exact = listOf(word("The solar panels. And solar panels. di la 42, abc xyz."))
        for (tag in listOf("", "und", "UND_us", "-GB")) {
            assertEquals(tag, "solar panels", RecurringTitle.topics(exact, tag))
            assertEquals(tag, "solar panels", RecurringTitle.topics(exact + word("the"), tag))
            for (extra in listOf("AI", "x", "dell’energia")) {
                assertNull(tag, RecurringTitle.topics(exact + word(extra), tag))
            }
        }
    }

    @Test fun canonicalSpellingAndRemainingMarks() {
        val text = "cafe\u0301 nero. CAFÉ NERO. q\u0307bit design. Q\u0307BIT DESIGN."
        assertEquals("café nero · q\u0307bit design", RecurringTitle.topics(listOf(word(text)), "it"))
    }

    @Test fun turkishLocaleDoesNotChangeLanguageOrPairKeys() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            val words = listOf(word("INDICE FISCALE. indice fiscale."))
            assertEquals("INDICE FISCALE", RecurringTitle.topics(words, "IT-IT"))
        } finally {
            Locale.setDefault(original)
        }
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
        assertEquals("Cloud costs", RecurringTitle.topics(words, "en"))
        // Generous CI CPU budget for two linear scans. A pairwise comparison would need billions of steps.
        assertTrue(cpu.currentThreadCpuTime - before < 5_000_000_000L)
    }
}
