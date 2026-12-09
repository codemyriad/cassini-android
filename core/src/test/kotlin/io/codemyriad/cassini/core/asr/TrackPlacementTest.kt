package io.codemyriad.cassini.core.asr

import io.codemyriad.cassini.core.format.QuotePairing
import io.codemyriad.cassini.core.format.Word
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Stage 4 and Stage 6 edge cases the shared D-1353 vectors leave out (D-1357). */
class TrackPlacementTest {
    private fun w(text: String, startMs: Long, endMs: Long, speaker: String = "s") = Word(speaker, startMs, endMs, text)

    @Test fun presenceIsJudgedOnTheTrackClockNotTheSessionClock() {
        // A track starting 1 s into the session: its words sit 1000 ms later than its samples.
        val presence = listOf(SampleRange(0, 16_000))
        val words = listOf(w("inside", 1_100, 1_300), w("outside", 2_100, 2_300))
        assertEquals(listOf(words[0]), TrackPlacement.keepWords(words, presence, offsetMs = 1_000.0))
    }

    @Test fun ownershipWindowsDropWordsOutsideTheSourcesTime() {
        val windows = listOf(OwnershipWindow(0.0, 1_000.0), OwnershipWindow(1_500.0, null))
        val words = listOf(w("owned", 100, 300), w("hole", 1_100, 1_300), w("again", 1_600, 1_800))
        assertEquals(listOf(words[0], words[2]), TrackPlacement.keepWords(words, null, ownershipWindows = windows))
    }

    @Test fun placementTrimsAndDropsEmptyWordsAndClampsToTheSegment() {
        val raw = listOf(w(" a ", 100, 200), w("  ", 300, 400), w("late", 900, 1_400))
        val placed = TrackPlacement.placeWords(raw, CohereSpan(16_000, 32_000), 16_000, speaker = "me")
        assertEquals(listOf(w("a", 1_100, 1_200, "me"), w("late", 1_900, 2_000, "me")), placed)
    }

    @Test fun everyUnicodeNumberIsSpeechForD16() {
        assertTrue(TokenWords.speechBearing("²"))
        assertTrue(TokenWords.speechBearing("½"))
        assertTrue(TokenWords.speechBearing("Ⅷ"))
        assertTrue(TokenWords.speechBearing("𐐀"))
        assertFalse(TokenWords.speechBearing(".,!?"))
        // "x²" gets its end from the superscript piece too.
        val got = TokenWords.timedWordsFromTokens(
            arrayOf("▁x", "²", "."),
            floatArrayOf(1f, 1.2f, 1.5f),
            floatArrayOf(.2f, .2f, .1f),
        )
        assertEquals(listOf(w("x².", 1_000, 1_400, "spk_1")), got.map { it.word })
    }

    @Test fun quotePairingLeavesQuoteFreeWordsUntouched() {
        val words = listOf(w("plain", 0, 100), w("text", 100, 200, "t"))
        assertTrue(words === QuotePairing.apply(words))
        val quoted = listOf(w("\"one", 0, 100), w("two\"\"", 100, 200))
        assertEquals(listOf(w("\u201Cone", 0, 100), w("two\u201D", 100, 200)), QuotePairing.apply(quoted))
    }
}
