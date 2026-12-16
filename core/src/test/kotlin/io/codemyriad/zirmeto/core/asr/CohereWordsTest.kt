package io.codemyriad.zirmeto.core.asr

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.format.TimedWord
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory

class CohereWordsTest {
    /**
     * D-1483: a mixed English and Mandarin run of the patched runtime (synthetic fixture `asr/cohere-mixed-script.json`)
     * gives distinct, ordered Mandarin words inside the span that the unpatched runtime gave one word. The English
     * words, their punctuation and the speaker stay as they were.
     */
    @Test fun aMixedScriptRunGivesEachMandarinPieceItsOwnTimedWord() {
        val fixture = mixedScriptFixture()
        val coarse = fixture.run("unpatched")
        val fine = fixture.run("patched")
        val passage = coarse.single { it.word.text.startsWith("Um,") }.word
        assertEquals(6_500L, passage.endMs - passage.startMs)

        val mandarin = fine.filter { word -> word.word.text.any { Character.UnicodeScript.of(it.code) == HAN } }
        assertEquals(
            listOf("我", "今天", "吃", "了", "一", "碗", "面,", "很", "好", "吃。"),
            mandarin.map { it.word.text },
        )
        val ordered = mandarin.zipWithNext().all { (a, b) ->
            a.word.startMs < b.word.startMs && a.word.endMs <= b.word.startMs
        }
        assertTrue(ordered)
        assertTrue(mandarin.all { it.word.startMs >= passage.startMs && it.word.endMs <= passage.endMs })
        assertTrue(mandarin.all { it.word.endMs > it.word.startMs && it.word.endMs - it.word.startMs < 2_000L })

        val english = { words: List<TimedWord> ->
            words.filter { word -> word.word.text.none { Character.UnicodeScript.of(it.code) == HAN } }
        }
        assertEquals(english(coarse).map { it.word }, english(fine).map { it.word }.filter { it.text != "Um," })
        assertEquals("Um,", fine[6].word.text)
        assertTrue(fine.all { it.word.speaker == "spk_1" })
    }

    /** An existing coarse row keeps its one span: no word times are invented for the characters inside it. */
    @Test fun aCoarseMixedScriptRowStaysOneWordWithItsOwnSpan() {
        val coarse = mixedScriptFixture().run("unpatched")
        val passage = coarse[6].word
        assertEquals("Um,我今天吃了一碗面,很好吃。", passage.text)
        assertEquals(3_000L to 9_500L, passage.startMs to passage.endMs)
        assertEquals(9, coarse.size)
    }

    /**
     * D-1483: the patched grouping gives a supplementary-plane Han character such as 𠮷 (two UTF-16 units) its own row
     * (rows captured by `scripts/cohere-grouping-check.sh`, fixture `asr/cohere-supplementary-han.json`). It is a word
     * with its own time, at the start of a run, mid-sentence and with punctuation, not punctuation that is dropped or
     * joins the word before it.
     */
    @Test fun aSupplementaryHanCharacterIsAWordWithItsOwnTime() {
        val fixture = fixture("/asr/cohere-supplementary-han.json")
        for (name in listOf("leading", "middle", "punctuated")) {
            val rows = fixture.getJSONArray(name)
            val words = fixture.run(name)
            assertEquals(name, List(rows.length()) { rows.getJSONArray(it).getString(0) }, words.map { it.word.text })
            assertEquals(name, List(rows.length()) { rows.getJSONArray(it).getLong(1) }, words.map { it.word.startMs })
            assertEquals(name, List(rows.length()) { rows.getJSONArray(it).getLong(2) }, words.map { it.word.endMs })
        }
        assertEquals("𠮷", fixture.run("leading").first().word.text)
        assertEquals(700L to 940L, fixture.run("middle")[3].word.let { it.startMs to it.endMs })
    }

    @Test fun lettersAndDigitsAreJudgedByCodePoint() {
        val words = CohereWords.fromRun(
            arrayOf("\uD842\uDFB7", "\uD835\uDFD9", "\uD83D\uDE00", "𠮷"),
            longArrayOf(0, 100, 200, 300),
            longArrayOf(100, 200, 300, 400),
        )
        // 𠮷 and MATHEMATICAL DOUBLE-STRUCK DIGIT ONE are words; an emoji has no letter, so it joins the word before.
        assertEquals(listOf("𠮷", "\uD835\uDFD9\uD83D\uDE00", "𠮷"), words.map { it.word.text })
    }

    private fun mixedScriptFixture(): JSONObject = fixture("/asr/cohere-mixed-script.json")

    private fun fixture(path: String): JSONObject {
        val stream = checkNotNull(javaClass.getResourceAsStream(path))
        return JSONObject(stream.bufferedReader(Charsets.UTF_8).use { it.readText() })
    }

    private fun JSONObject.run(name: String): List<TimedWord> {
        val rows: JSONArray = getJSONArray(name)
        val texts = Array(rows.length()) { rows.getJSONArray(it).getString(0) }
        val starts = LongArray(rows.length()) { rows.getJSONArray(it).getLong(1) }
        val ends = LongArray(rows.length()) { rows.getJSONArray(it).getLong(2) }
        return CohereWords.fromRun(texts, starts, ends)
    }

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

    private companion object {
        val HAN: Character.UnicodeScript = Character.UnicodeScript.HAN
    }
}
