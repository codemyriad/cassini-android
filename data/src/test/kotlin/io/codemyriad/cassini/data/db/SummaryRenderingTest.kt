package io.codemyriad.cassini.data.db

import org.junit.Assert.assertEquals
import org.junit.Test

class SummaryRenderingTest {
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
