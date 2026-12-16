package io.codemyriad.cassini.core.llm

import io.codemyriad.cassini.core.llm.TextRules.B
import java.text.Normalizer

/**
 * Title sanitizer and script-aware anti-generic validator, a port of `cassini-summary-llm` `bin/fast_title.py` and
 * the title helpers of `bin/summary_harness.py`. Titles keep the transcript's language; they are never translated.
 */
@Suppress("TooManyFunctions") // one port of the reference title rules, kept together for parity review
object TitleRules {
    const val MAX_TITLE_RUNES = 80
    private const val MIN_TITLE_WORDS = 2
    private const val MAX_TITLE_WORDS = 10
    private const val SANITIZE_ROUNDS = 3
    private const val MIN_CJK_CHARS = 3
    private const val MIN_CJK_TITLE = 4
    private const val MAX_CJK_TITLE = 28
    private val CJK_TITLE_LENGTH = MIN_CJK_TITLE..MAX_CJK_TITLE
    private const val MIN_COMPOUND = 7
    private const val MIN_STEM = 3
    private const val MAX_COMPOUND_DEPTH = 2

    private const val MONTHS = "jan(?:uary|vier)?|feb(?:ruary|braio)?|f[ée]v(?:rier)?|mar(?:ch|zo|s|ço|co)?|m[äa]rz|" +
        "apr(?:il|ile)?|avr(?:il)?|abr(?:il)?|may|mai|maggio|mayo|maio|jun(?:e|i|io)?|giugno|juin|junho|jul(?:y|i|io)?|" +
        "luglio|juil(?:let)?|julho|aug(?:ust)?|agosto|ao[uû]t|sep(?:t|tember|tembre|tiembre)?|settembre|setembro|" +
        "oct(?:ober|obre)?|okt(?:ober)?|ottobre|octubre|outubro|nov(?:ember|embre|embro)?|dec(?:ember)?|" +
        "dez(?:ember|embro)?|dic(?:iembre)?|dicembre|d[ée]c(?:embre)?|gen(?:naio)?|ene(?:ro)?|janeiro|januar|februar|" +
        "febrero|fevereiro|marzo"
    private const val WEEKDAYS = "monday|tuesday|wednesday|thursday|friday|saturday|sunday|luned[iì]|marted[iì]|" +
        "mercoled[iì]|gioved[iì]|venerd[iì]|sabato|domenica|lundi|mardi|mercredi|jeudi|vendredi|samedi|dimanche|" +
        "montag|dienstag|mittwoch|donnerstag|freitag|samstag|sonntag|lunes|martes|mi[ée]rcoles|jueves|viernes|" +
        "s[áa]bado|domingo|segunda(?:-feira)?|ter[çc]a(?:-feira)?|quarta(?:-feira)?|quinta(?:-feira)?|sexta(?:-feira)?"
    private val DATES = listOf(
        Regex("$B\\d{4}-\\d{1,2}-\\d{1,2}(?:[T ]\\d{1,2}:\\d{2}(?::\\d{2})?Z?)?$B"),
        Regex("$B\\d{1,2}[./]\\d{1,2}[./]\\d{2,4}$B"),
        Regex(
            "$B\\d{1,2}(?:st|nd|rd|th|er|º|°)?\\.?\\s+(?:de\\s+)?(?:$MONTHS)\\.?(?:\\s+(?:de\\s+)?\\d{4})?$B",
            RegexOption.IGNORE_CASE
        ),
        Regex("$B(?:$MONTHS)\\.?\\s+\\d{1,2}(?:st|nd|rd|th)?(?:,?\\s+\\d{4})?$B", RegexOption.IGNORE_CASE),
        Regex("$B(?:$MONTHS)\\s+\\d{4}$B", RegexOption.IGNORE_CASE),
        Regex("$B\\d{1,2}[:h.]\\d{2}\\s*(?:am|pm|uhr|h)?$B", RegexOption.IGNORE_CASE),
        Regex("$B(?:$WEEKDAYS)$B", RegexOption.IGNORE_CASE),
    )
    private val PREFIX = Regex(
        "^(?:(?:suggested|proposed|best|final|meeting|recording|session)\\s+)?" +
            "(?:title|titolo|titre|titel|t[íi]tulo|topic|subject|oggetto|sujet|thema|tema|assunto|asunto|" +
            "meeting|riunione|r[ée]union|besprechung|sitzung|reuni[óo]n|reuni[ãa]o|candidate|candidato)" +
            "(?:\\s*\\d+)?(?:\\s*[:：]|\\s+[-–—])\\s*",
        RegexOption.IGNORE_CASE,
    )
    private val DANGLING = Regex(
        "\\s+(?:on|at|of|from|del|dell'|il|alle|di|du|le|à|au|vom|am|um|ab|el|de|del|las|a|do|da|às|em)$",
        RegexOption.IGNORE_CASE,
    )
    private const val QUOTES = "\"'`“”„‟‘’‚‛«»‹›「」『』"
    private const val EDGE = " \t-–—_|·•,;:.!/\\*#>~"
    private val LIST_MARK = Regex("^(?:#{1,6}\\s*|>\\s*|[-*+•]\\s+|\\d{1,2}[.)]\\s+)")
    private val EMPHASIS = Regex("(\\*\\*|__|\\*|_|`)(.+?)\\1")
    private val EMPTY_BRACKETS = Regex("\\(\\s*\\)|\\[\\s*\\]")
    private val RATIO = Regex("(?<=\\d):(?=\\d)")
    private val COLON = Regex("\\s*[:：]\\s*")
    private val SLASH = Regex("\\s*[/\\\\]\\s*")
    private val SEPARATOR_RUN = Regex("(?:\\s*[-–—|·,;]\\s*){2,}")
    private val ELISION = Regex("['’]")
    private val INFLECTIONS = listOf("es", "en", "er", "em", "e", "s", "n")
    private val CJK = Regex("[\\u3040-\\u30ff\\u3400-\\u4dbf\\u4e00-\\u9fff\\uac00-\\ud7af]")
    private val SPACES = Regex("\\s+")

    /** The combining dakuten and handakuten. */
    private const val KANA_VOICING = "\u3099\u309a"
    private val GENERIC_CJK = setOf(
        "会議", "ミーティング", "議事録", "要約", "会議要約", "定例会議", "定例", "打ち合わせ", "会议", "会议纪要", "会议总结", "总结",
        "例会", "회의", "회의록", "요약",
    )

    private val GENERIC_WORDS: Set<String> = Stopwords.GENERIC_TEXT_WORDS.map(::fold).toSet()
    private val STOP_FOLDED: Set<String> = (Stopwords.EVERY + Stopwords.EXTRA_TITLE_STOPWORDS).map(::fold).toSet()

    /**
     * Casefolded and accent-free, for vocabulary lookups. Kana voicing marks are letters, not accents, so they stay.
     * The result is composed again: Hangul syllables and voiced kana are single characters, as in ordinary text.
     */
    fun fold(text: String): String {
        val bare = Normalizer.normalize(TextRules.fold(text), Normalizer.Form.NFKD).filter {
            Character.getType(it) != Character.NON_SPACING_MARK.toInt() || it in KANA_VOICING
        }
        return Normalizer.normalize(bare, Normalizer.Form.NFC)
    }

    /**
     * Cleans a model-written title: markdown, quotes, `Title:` prefixes, dates and weekdays, emoji and the characters
     * the Cassini file-name rules forbid (`/`, `:`, `\`, controls, leading or trailing dots and spaces).
     */
    fun sanitize(raw: String): String {
        var text = Normalizer.normalize(raw, Normalizer.Form.NFKC)
        text = TextRules.splitLines(text).firstOrNull { it.isNotBlank() }.orEmpty()
        var rounds = 0
        while (rounds++ < SANITIZE_ROUNDS) {
            val before = text
            text = LIST_MARK.replaceFirst(text.trim(), "")
            text = EMPHASIS.replace(text, "$2")
            text = text.trim().trim { it in QUOTES }.trim()
            text = PREFIX.replaceFirst(text, "")
            if (text == before) break
        }
        var dated = false
        for (pattern in DATES) {
            val replaced = pattern.replace(text, " ")
            dated = dated || replaced != text
            text = replaced
        }
        text = EMPTY_BRACKETS.replace(text, " ")
        text = RATIO.replace(text, "-")
        text = COLON.replace(text, " - ")
        text = SLASH.replace(text, "-")
        text = dropUnsafe(text).replace("*", "").replace("#", "").replace("`", "")
        text = SEPARATOR_RUN.replace(TextRules.collapse(text), " - ")
        if (dated) text = DANGLING.replace(text.trim(), "")
        return TextRules.collapse(text.trim { it in EDGE || it in QUOTES })
    }

    /** Controls, format characters, unassigned code points and symbols such as emoji go. */
    private fun dropUnsafe(text: String): String = buildString {
        text.codePoints().forEach { cp ->
            val keep = when (Character.getType(cp).toByte()) {
                Character.CONTROL, Character.FORMAT, Character.PRIVATE_USE, Character.SURROGATE, Character.UNASSIGNED,
                Character.OTHER_SYMBOL, Character.MODIFIER_SYMBOL,
                -> false
                else -> true
            }
            if (keep) appendCodePoint(cp)
        }
    }

    private fun speakerTokens(speakers: List<String>): Set<String> = speakers
        .flatMap { name -> TextRules.WORD.findAll(name).map { fold(it.value) } }
        .filter { it.isNotEmpty() }
        .toSet()

    /** Generic vocabulary, an inflection of it, or a compound of it ("teammeeting", "Wochenmeeting"). */
    private fun isGenericWord(word: String, depth: Int = 0): Boolean = word in GENERIC_WORDS ||
        isGenericInflection(word) ||
        (depth < MAX_COMPOUND_DEPTH && word.length >= MIN_COMPOUND && isGenericCompound(word, depth))

    private fun isGenericInflection(word: String): Boolean = INFLECTIONS.any { ending ->
        word.endsWith(ending) && word.length - ending.length >= MIN_STEM && word.dropLast(ending.length) in GENERIC_WORDS
    }

    private fun isGenericCompound(word: String, depth: Int): Boolean = (MIN_STEM until word.length - 2).any { cut ->
        val head = word.substring(0, cut)
        val generic = head in GENERIC_WORDS || (head.endsWith("s") && head.dropLast(1) in GENERIC_WORDS)
        generic && isGenericWord(word.substring(cut), depth + 1)
    }

    /** Distinct words of [title] that are not stopwords, generic meeting words, numbers or speaker names. */
    fun specificWords(title: String, speakers: List<String> = emptyList()): List<String> {
        val names = speakerTokens(speakers)
        val seen = LinkedHashSet<String>()
        for (token in TextRules.WORD.findAll(title)) {
            for (part in token.value.split(ELISION)) {
                val word = fold(part)
                val skip = word.length < 2 || word.all(Char::isDigit) || word in STOP_FOLDED || word in names || word in seen
                if (!skip && !isGenericWord(word)) seen += word
            }
        }
        return seen.toList()
    }

    fun titleWords(title: String): List<String> = TextRules.splitWords(
        title
    ).filter { word -> word.any(Char::isLetterOrDigit) }

    /** Null when [title] (already sanitized) is acceptable, else a short machine reason. */
    fun validate(title: String, speakers: List<String> = emptyList()): String? {
        val words = titleWords(title).size
        return when {
            title.isEmpty() -> "empty"
            TextRules.codePoints(title) > MAX_TITLE_RUNES -> "too_long"
            words < MIN_TITLE_WORDS -> "too_few_words"
            words > MAX_TITLE_WORDS -> "too_many_words"
            title.none(Char::isLetter) -> "no_letters"
            specificWords(title, speakers).isEmpty() -> "generic"
            else -> null
        }
    }

    private fun isCjk(text: String): Boolean {
        val cjk = CJK.findAll(text).count()
        return cjk >= MIN_CJK_CHARS && cjk * 2 >= TextRules.codePoints(SPACES.replace(text, ""))
    }

    /** Script-aware validation returning the specificity score, or null when [title] is not acceptable. */
    fun specificity(title: String, speakers: List<String>): Int? {
        val clean = sanitize(title)
        val compact = SPACES.replace(clean, "")
        return when {
            clean.isEmpty() -> null
            isCjk(clean) -> TextRules.codePoints(compact).takeIf { compact !in GENERIC_CJK && it in CJK_TITLE_LENGTH }
            validate(clean, speakers) == null -> specificWords(clean, speakers).size
            else -> null
        }
    }

    /** The most specific valid candidate, ties broken by the model's order; null when none is acceptable. */
    fun pickBest(candidates: List<String>, speakers: List<String>): String? = candidates
        .filter { it.isNotBlank() }
        .map(::sanitize)
        .filter { it.isNotEmpty() }
        .mapNotNull { candidate -> specificity(candidate, speakers)?.let { candidate to it } }
        .maxByOrNull { it.second }
        ?.first

    /** Honors the sanitized [bestTitle] when it passes script-aware validation; otherwise picks the best candidate. */
    fun selectRefinedTitle(bestTitle: String?, candidates: List<String>, speakers: List<String>): String? {
        val best = bestTitle?.let(::sanitize).orEmpty()
        return if (best.isNotEmpty() && specificity(best, speakers) != null) best else pickBest(candidates, speakers)
    }

    /**
     * fast_title `select_title`: `best_title` wins when it survives sanitizing and validation; otherwise the candidate
     * with the most specific words (ties: 3–7 words first, then the model's order).
     */
    fun selectFastTitle(bestTitle: String?, candidates: List<String>, speakers: List<String>): String? {
        val seen = HashSet<String>()
        val valid = ArrayList<Triple<Int, Boolean, String>>()
        (listOf(bestTitle) + candidates).forEachIndexed { order, raw ->
            if (raw == null) return@forEachIndexed
            val clean = sanitize(raw)
            if (clean.isNotEmpty() && !seen.add(fold(clean))) return@forEachIndexed
            if (validate(clean, speakers) == null) valid += Triple(order, order == 0 && bestTitle != null, clean)
        }
        val ranking = compareBy<Triple<Int, Boolean, String>>(
            { -specificWords(it.third, speakers).size },
            { if (titleWords(it.third).size in PREFERRED_WORDS) 0 else 1 },
            { it.first },
        )
        return valid.firstOrNull()?.takeIf { it.second }?.third ?: valid.minWithOrNull(ranking)?.third
    }

    private const val MIN_PREFERRED_WORDS = 3
    private const val MAX_PREFERRED_WORDS = 7
    private val PREFERRED_WORDS = MIN_PREFERRED_WORDS..MAX_PREFERRED_WORDS
}
