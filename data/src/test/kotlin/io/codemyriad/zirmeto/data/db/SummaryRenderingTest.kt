package io.codemyriad.zirmeto.data.db

import io.codemyriad.zirmeto.core.llm.SummaryPrompt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SummaryRenderingTest {
    @Test fun singleSpeakerQuestionDoesNotProtectAnEntireLecture() {
        val phrase = "the team is working on the design of the application".split(" ")
        val words = List(18_000) {
            SummaryWord("a", "Alex", null, if (it == 9000) "today?" else phrase[it % phrase.size])
        }
        val rendered = SummaryDao.render(words) { error("Named speaker") }
        val compiled = SummaryPrompt.compile(rendered, 16384)
        assertTrue(compiled.compressed)
        assertTrue(compiled.text.contains("today?"))
        assertTrue(rendered.lineSequence().all { it.startsWith("Alex: ") })
    }

    @Test fun longAlternatingTranscriptResolvesEachNameOnce() {
        val words = List(100_000) { SummaryWord("raw-${it % 2}", "", null, "word") }
        var resolutions = 0
        val rendered = SummaryDao.render(words) {
            resolutions++
            "Speaker $it"
        }
        assertEquals(2, resolutions)
        assertEquals("Speaker 1: word\nSpeaker 2: word\n".repeat(50_000).trimEnd(), rendered)
    }
}
