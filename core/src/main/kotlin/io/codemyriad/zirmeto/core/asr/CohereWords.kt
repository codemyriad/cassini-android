package io.codemyriad.zirmeto.core.asr

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.format.TimedWord
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.requireUser

/**
 * The words of one `transcribe.cpp` 0.6.0 run of Cohere Transcribe 2 Nano (D-1341), as zirmeto-ux
 * `docs/COHERE-TRANSCRIBE-2.0-NANO-Q4-POC.md` section 2 describes its C API: `transcribe_n_words` /
 * `transcribe_get_word` give each word's text with its punctuation and its `t0_ms` / `t1_ms` (10 ms resolution) from the
 * start of the buffer that was decoded, so [WordGate.offsetDecoderWords] places them like Parakeet's.
 */
object CohereWords {
    /** Run statuses shared by transcribe.cpp and zirmeto-inference (`inference.h`). */
    const val STATUS_OK = 0
    const val STATUS_ABORTED = 13
    const val STATUS_OUTPUT_TRUNCATED = 18
    const val STATUS_OUTPUT_REPETITION = 19

    /** The most threads a session may use: ggml's spin barriers regress 4.5x when cores are oversubscribed. */
    const val MAX_THREADS = 4

    /**
     * Whether a run's [status] carries words: a truncated or repeating output is still a partial transcript, which the
     * caller logs and keeps (zirmeto-ux POC doc, section 2, step 3).
     */
    fun resultBearing(status: Int): Boolean =
        status == STATUS_OK || status == STATUS_OUTPUT_TRUNCATED || status == STATUS_OUTPUT_REPETITION

    /** `n_threads = min(4, physical_cores)`, at least one. */
    fun threads(physicalCores: Int): Int = physicalCores.coerceIn(1, MAX_THREADS)

    /**
     * Words from parallel arrays of one run, in the model's order. A word's whitespace is trimmed, and a word with
     * inner whitespace becomes one word per piece over the same span. A punctuation-only item has no audio of its own:
     * it is appended to the previous word's text (dropped when there is none), so it never becomes a zero-duration word
     * (bug class 6). Letters and digits are judged by code point, so a supplementary-plane character such as 𠮷 (two
     * UTF-16 units, neither a letter on its own) is a word, not punctuation (D-1483). Starts never move backwards (bug
     * class 4), and an end never precedes its start. A word's extension cap is its own end: the timestamps already
     * include its punctuation.
     */
    fun fromRun(texts: Array<String>, startsMs: LongArray, endsMs: LongArray): List<TimedWord> {
        requireUser(texts.size == startsMs.size && texts.size == endsMs.size, Failure.TIMINGS)
        val words = ArrayList<TimedWord>(texts.size)
        var previousStart = 0L
        for (i in texts.indices) {
            requireUser(startsMs[i] >= 0 && endsMs[i] >= 0, Failure.TIMINGS)
            val pieces = texts[i].trim().split(WHITESPACE).filter { it.isNotEmpty() }
            val marksOnly = pieces.none { piece -> piece.codePoints().anyMatch { Character.isLetterOrDigit(it) } }
            when {
                pieces.isEmpty() -> Unit
                marksOnly -> appendToLast(words, pieces.joinToString(""))
                else -> {
                    val start = maxOf(startsMs[i], previousStart)
                    val end = maxOf(start, endsMs[i])
                    previousStart = start
                    pieces.forEach { words += TimedWord(Word(SPEAKER, start, end, it), end) }
                }
            }
        }
        return words
    }

    /** Punctuation without audio of its own joins the previous word; with none before it, it is dropped. */
    private fun appendToLast(words: MutableList<TimedWord>, marks: String) {
        val last = words.lastOrNull() ?: return
        words[words.lastIndex] = last.copy(word = last.word.copy(text = last.word.text + marks))
    }

    private const val SPEAKER = "spk_1"
    private val WHITESPACE = Regex("\\s+")
}
