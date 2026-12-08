package io.codemyriad.cassini.core.asr

import io.codemyriad.cassini.core.Failure
import io.codemyriad.cassini.core.UserFacingException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory

class CohereWordsTest {
    @Test fun wordsKeepTheirTenMillisecondTimesAndPunctuation() {
        val words = CohereWords.fromRun(
            arrayOf(" Hello,", " world."),
            longArrayOf(120, 480),
            longArrayOf(400, 910),
        )
        assertEquals(listOf("Hello,", "world."), words.map { it.word.text })
        assertEquals(listOf(120L, 480L), words.map { it.word.startMs })
        assertEquals(listOf(400L, 910L), words.map { it.word.endMs })
        assertEquals(listOf(400L, 910L), words.map { it.extentCapMs })
        assertTrue(words.all { it.word.speaker == "spk_1" })
    }

    @Test fun punctuationOnlyItemsJoinThePreviousWordAndNeverStandAlone() {
        val words = CohereWords.fromRun(
            arrayOf("?", "Yes", " ", "!", "no"),
            longArrayOf(0, 100, 300, 300, 500),
            longArrayOf(0, 250, 300, 300, 700),
        )
        assertEquals(listOf("Yes!", "no"), words.map { it.word.text })
        assertEquals(listOf(100L, 500L), words.map { it.word.startMs })
    }

    @Test fun startsNeverMoveBackwardsAndEndsNeverPrecedeStarts() {
        val words = CohereWords.fromRun(arrayOf("a", "b", "c"), longArrayOf(500, 400, 900), longArrayOf(600, 450, 800))
        assertEquals(listOf(500L, 500L, 900L), words.map { it.word.startMs })
        assertEquals(listOf(600L, 500L, 900L), words.map { it.word.endMs })
    }

    @Test fun innerWhitespaceSplitsAWordOverTheSameSpan() {
        val words = CohereWords.fromRun(arrayOf("New  York"), longArrayOf(10), longArrayOf(90))
        assertEquals(listOf("New", "York"), words.map { it.word.text })
        assertTrue(words.all { it.word.startMs == 10L && it.word.endMs == 90L })
    }

    @Test fun mismatchedOrNegativeTimingsFailAsTimings() {
        val sizes = assertThrows(UserFacingException::class.java) {
            CohereWords.fromRun(arrayOf("a"), longArrayOf(), longArrayOf())
        }
        assertEquals(Failure.TIMINGS, sizes.failure)
        val negative = assertThrows(UserFacingException::class.java) {
            CohereWords.fromRun(arrayOf("a"), longArrayOf(-10), longArrayOf(0))
        }
        assertEquals(Failure.TIMINGS, negative.failure)
    }

    @Test fun truncatedAndRepeatingRunsStillCarryWords() {
        assertTrue(CohereWords.resultBearing(0))
        assertTrue(CohereWords.resultBearing(18))
        assertTrue(CohereWords.resultBearing(19))
        assertFalse(CohereWords.resultBearing(1))
        assertFalse(CohereWords.resultBearing(-1))
    }

    @Test fun threadsAreCappedAtFourPhysicalCores() {
        assertEquals(1, CohereWords.threads(0))
        assertEquals(1, CohereWords.threads(1))
        assertEquals(2, CohereWords.threads(2))
        assertEquals(4, CohereWords.threads(4))
        assertEquals(4, CohereWords.threads(8))
    }

    @Test fun aLongRunIsLinear() {
        // Bug class 1: thread CPU time of 2N words stays within a generous multiple of N (D88: no wall clock).
        fun run(n: Int): Long {
            val texts = Array(n) { if (it % 7 == 6) "," else "w$it" }
            val starts = LongArray(n) { it * 10L }
            val ends = LongArray(n) { it * 10L + 9 }
            val bean = ManagementFactory.getThreadMXBean()
            val began = bean.currentThreadCpuTime
            repeat(3) { CohereWords.fromRun(texts, starts, ends) }
            return bean.currentThreadCpuTime - began
        }
        run(20_000)
        val small = run(50_000)
        val large = run(100_000)
        assertTrue("2N took $large ns against N $small ns", large < small * 6 + 50_000_000)
    }
}
