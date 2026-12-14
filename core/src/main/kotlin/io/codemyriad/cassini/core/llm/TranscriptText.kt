package io.codemyriad.cassini.core.llm

import java.util.Locale

/**
 * Text primitives shared by the summary and title harness, ported from `codemyriad/cassini-summary-llm`
 * (`bin/summary_harness.py`, `bin/fast_title.py`). Python's Unicode `\w` and `\b` differ between the JVM (ASCII `\b`
 * since JDK 19) and Android's ICU regex engine, so every pattern spells out its word class and boundary.
 */
internal object TextRules {
    /** Python's Unicode word character minus `_`, plus combining marks so Indic and decomposed words stay whole. */
    const val ALNUM = "\\p{L}\\p{M}\\p{N}"

    /** Python's Unicode `\w`. */
    const val WORD_CHAR = "[${ALNUM}_]"

    /** Python's Unicode `\b`, identical on the JVM and on Android. */
    const val B = "(?:(?<=$WORD_CHAR)(?!$WORD_CHAR)|(?<!$WORD_CHAR)(?=$WORD_CHAR))"

    /** `[^\W_]+`: a run of letters, marks and digits. */
    val ALNUM_RUN = Regex("[$ALNUM]+")

    /** fast_title `WORD`: alphanumeric runs joined by apostrophes ("c'è", "don't"). */
    val WORD = Regex("[$ALNUM]+(?:['’][$ALNUM]+)*")

    private val WHITESPACE = Regex("[\\s\\p{Z}]+")

    /** Python's `str.split()`: words separated by any Unicode whitespace. */
    fun splitWords(text: String): List<String> = text.split(WHITESPACE).filter { it.isNotEmpty() }

    /** Python's `" ".join(text.split())`. */
    fun collapse(text: String): String = splitWords(text).joinToString(" ")

    fun fold(text: String): String = text.lowercase(Locale.ROOT)

    /** Python's `str.splitlines()`: no trailing empty line, and no line at all for empty text. */
    fun splitLines(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val lines = text.lines()
        return if (lines.last().isEmpty()) lines.dropLast(1) else lines
    }

    /** UTF-8 byte length without allocating. */
    fun utf8Length(text: String): Int {
        var bytes = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            bytes += when {
                c.code < UTF8_ONE_BYTE -> 1
                c.code < UTF8_TWO_BYTES -> 2
                Character.isHighSurrogate(c) && i + 1 < text.length && Character.isLowSurrogate(text[i + 1]) -> {
                    i++
                    UTF8_FOUR_BYTES
                }
                else -> UTF8_THREE_BYTES
            }
            i++
        }
        return bytes
    }

    /** A cut index that never separates a surrogate pair (Python slices by code point). */
    fun safeCut(text: String, index: Int): Int {
        val bounded = index.coerceIn(0, text.length)
        return if (bounded in 1 until text.length && Character.isLowSurrogate(text[bounded]) &&
            Character.isHighSurrogate(text[bounded - 1])
        ) {
            bounded - 1
        } else {
            bounded
        }
    }

    fun codePoints(text: String): Int = text.codePointCount(0, text.length)

    private const val UTF8_ONE_BYTE = 0x80
    private const val UTF8_TWO_BYTES = 0x800
    private const val UTF8_THREE_BYTES = 3
    private const val UTF8_FOUR_BYTES = 4
}

/** Token counting: the runtime's tokenizer when it has one, else the UTF-8 byte upper bound. */
fun interface TokenCounter {
    fun count(text: String): Int

    companion object {
        /**
         * Every byte-level BPE or SentencePiece tokenizer emits at most one token per UTF-8 byte, so the byte length
         * never undercounts CJK, UUIDs, dense punctuation or an unknown future tokenizer.
         */
        val ESTIMATE = TokenCounter { TextRules.utf8Length(it) }

        fun of(backend: LlmBackend?): TokenCounter = if (backend == null) {
            ESTIMATE
        } else {
            TokenCounter { text -> backend.countTokens(text)?.takeIf { it >= 0 } ?: TextRules.utf8Length(text) }
        }
    }
}

/** Speaker roster and primary language of a plain-text transcript (`Speaker: text` or `[hh:mm:ss] Speaker: text`). */
object TranscriptText {
    private const val MAX_SPEAKERS = 24
    private const val MAX_LABEL = 48
    private const val LANGUAGE_WORDS = 5000
    private const val MIN_LANGUAGE_HITS = 5
    private const val LANGUAGE_MARGIN = 1.2

    private val SPEAKER_LINE = Regex(
        "^\\s*(?:\\[\\d{1,2}:\\d{2}(?::\\d{2})?\\]\\s*)?" +
            "(\\p{L}[${TextRules.ALNUM}_\\s.'’\\-/]{0,48}?)\\s*:\\s+\\S",
    )
    private val NOT_SPEAKERS = setOf("http", "https", "note", "date", "time", "subject", "title")

    /** Canonical speaker labels in order of first appearance, case-insensitively distinct, at most 24. */
    fun speakers(transcript: String): List<String> {
        val seen = LinkedHashMap<String, String>()
        val labels = transcript.lineSequence()
            .mapNotNull { line -> SPEAKER_LINE.find(line)?.groupValues?.get(1)?.let(TextRules::collapse) }
            .filter { it.isNotEmpty() && it.length <= MAX_LABEL && TextRules.fold(it) !in NOT_SPEAKERS }
        for (label in labels) {
            seen.putIfAbsent(TextRules.fold(label), label)
            if (seen.size >= MAX_SPEAKERS) break
        }
        return seen.values.toList()
    }

    /** fast_title words: casefolded, with the typographic apostrophe normalized. */
    internal fun words(text: String): Sequence<String> =
        TextRules.WORD.findAll(text).map { TextRules.fold(it.value).replace('’', '\'') }

    /** Best-guess EN/IT/FR/DE/ES/PT code from marker words, or null when unclear or mixed. */
    fun detectLanguage(text: String): String? {
        val counts = LinkedHashMap<String, Int>()
        for (word in words(text).take(LANGUAGE_WORDS)) {
            for ((language, markers) in Stopwords.MARKERS) {
                if (word in markers) counts[language] = (counts[language] ?: 0) + 1
            }
        }
        val ranked = counts.entries.sortedByDescending { it.value }
        val best = ranked.firstOrNull() ?: return null
        val runnerUp = ranked.getOrNull(1)?.value ?: 0
        return best.key.takeIf { best.value >= MIN_LANGUAGE_HITS && best.value >= LANGUAGE_MARGIN * runnerUp }
    }

    /** English name of a supported code ("it", "pt-BR") or name ("Italian"); null for unknown or mixed. */
    fun languageName(code: String?): String? {
        val value = code?.trim().orEmpty()
        val titled = value.lowercase(Locale.ROOT).replaceFirstChar { it.titlecase(Locale.ROOT) }
        return when {
            value.isEmpty() -> null
            titled in Stopwords.NAMES.values -> titled
            else -> Stopwords.NAMES[TextRules.fold(value.split('-', '_').first())]
        }
    }
}
