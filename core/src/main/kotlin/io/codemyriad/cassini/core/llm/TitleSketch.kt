package io.codemyriad.cassini.core.llm

import kotlin.math.ln
import kotlin.math.ln1p
import kotlin.math.sqrt

/**
 * The deterministic, high-signal opening sketch for the instant (Stage 1) title, a port of `cassini-summary-llm`
 * `bin/fast_title.py` `build_title_sketch`: the speaker roster, about 30% opening turns, 20% closing turns and the
 * most topic-dense middle turns, never more than 800 estimated tokens. Near-linear in the transcript.
 */
@Suppress("TooManyFunctions") // one port of the reference sketch builder, kept together for parity review
object TitleSketch {
    const val HARD_CAP = 800
    const val DEFAULT_TOKENS = 750
    private const val MIN_BUDGET = 32
    private const val PER_TURN_TOKENS = 48
    private const val MIN_PER_TURN = 12
    private const val PER_TURN_DIVISOR = 8
    private const val MAX_ROSTER = 8
    private const val ROSTER_NAME_TOKENS = 12
    private const val SPLIT_TURN_WORDS = 120
    private const val PIECE_WORDS = 80
    private const val MAX_LABEL_WORDS = 4
    private const val SUBSTANTIVE_WORDS = 4
    private const val EDGE_TURNS = 12
    private const val OPENING_SHARE = 0.30
    private const val CLOSING_SHARE = 0.20
    private const val MIN_TERMS = 3
    private const val MIN_TERM_LENGTH = 3
    private const val REPEAT_SHARE = 0.6
    private const val MIN_LEFT = 12
    private const val OPENING = "Opening:"
    private const val HIGHLIGHTS = "Highlights:"
    private const val CLOSING = "Closing:"
    private const val BYTES_PER_TOKEN = 3
    private const val TOKENS_PER_TWO_WORDS = 3
    private const val ELLIPSIS = " …"
    private const val TAIL_CHARS = 2
    private val SENTENCE_ENDS = setOf(".", "!", "?")
    private val HEADER_RESERVE = listOf(OPENING, HIGHLIGHTS, CLOSING).sumOf { (it.length + 1 + 2) / BYTES_PER_TOKEN }

    private val TIMESTAMP = Regex("^[ \\t]*\\[(?:\\d+:)?\\d{1,2}:\\d{2}(?:[.,]\\d+)?\\][ \\t]*")
    private val SPEAKER = Regex("([^:\\r\\n\\[\\]]{1,60}?):[ \\t]+").toPattern()
    private val NOT_LABELS = setOf("http", "https", "ftp", "mailto")

    /** Conservative token estimate; sub-additive, so joined lines never cost more than their sum. */
    fun cost(text: String): Int =
        if (text.isEmpty()) 0 else maxOf(1, estimate(TextRules.utf8Length(text), TextRules.splitWords(text).size))

    /** The larger of a third of the UTF-8 bytes and one and a half tokens per word, both rounded up. */
    private fun estimate(bytes: Int, words: Int): Int =
        maxOf((bytes + 2) / BYTES_PER_TOKEN, (TOKENS_PER_TWO_WORDS * words + 1) / 2)

    private fun speakerLabel(line: String, start: Int): Pair<String, Int>? {
        val matcher = SPEAKER.matcher(line).region(start, line.length)
        if (!matcher.lookingAt()) return null
        val label = matcher.group(1).trim().trim('*').trim()
        val valid = label.isNotEmpty() && TextRules.splitWords(label).size <= MAX_LABEL_WORDS && label.any(Char::isLetter) &&
            TextRules.fold(label) !in NOT_LABELS
        return if (valid) label to matcher.end() else null
    }

    /** (speaker, text) turns in transcript order; unlabeled lines continue the previous turn; long turns split. */
    fun turns(transcript: String): List<Pair<String, String>> {
        val raw = ArrayList<Pair<String, MutableList<String>>>()
        for (line in TextRules.splitLines(transcript)) {
            val stamp = TIMESTAMP.find(line)
            val found = speakerLabel(line, stamp?.range?.last?.plus(1) ?: 0)
            val position = found?.second ?: stamp?.range?.last?.plus(1) ?: 0
            val speaker = found?.first ?: raw.lastOrNull()?.first.orEmpty()
            val text = TextRules.collapse(line.substring(position))
            if (text.isEmpty()) continue
            if ((found != null || raw.isEmpty()) && raw.lastOrNull()?.first != speaker) {
                raw += speaker to mutableListOf(text)
            } else {
                raw.last().second += text
            }
        }
        return raw.flatMap { (speaker, parts) ->
            val words = TextRules.splitWords(parts.joinToString(" "))
            if (words.size <= SPLIT_TURN_WORDS) {
                listOf(speaker to words.joinToString(" "))
            } else {
                words.chunked(PIECE_WORDS).map { speaker to it.joinToString(" ") }
            }
        }
    }

    /** The leading words of [text] costing at most [budget], with an ellipsis when cut. */
    private fun clip(text: String, budget: Int): String {
        if (cost(text) <= budget) return text
        val out = ArrayList<String>()
        var bytes = 0
        for (word in TextRules.splitWords(text)) {
            val extra = TextRules.utf8Length(word) + if (out.isEmpty()) 0 else 1
            // Room for the ellipsis: its bytes and one more word.
            if (estimate(bytes + extra + TextRules.utf8Length(ELLIPSIS), out.size + 2) > budget) break
            out += word
            bytes += extra
        }
        return if (out.isEmpty()) "" else out.joinToString(" ") + ELLIPSIS
    }

    /** Content terms (casefolded, no stopwords) and the named-entity count of one turn. */
    private fun turnTerms(text: String): Pair<List<String>, Int> {
        val terms = ArrayList<String>()
        var entities = 0
        var sentenceStart = true
        for (match in TextRules.WORD.findAll(text)) {
            val token = match.value
            val lower = TextRules.fold(token).replace('’', '\'')
            val stop = lower in Stopwords.EVERY
            val upper = token.length > 1 && token.any(Char::isUpperCase) && token.none(Char::isLowerCase)
            val named = token.any(Char::isDigit) || upper || (token.first().isUpperCase() && !sentenceStart)
            if (!stop && named) entities++
            if (!stop && lower.length >= MIN_TERM_LENGTH && !lower.all(Char::isDigit)) terms += lower
            val end = match.range.last + 1
            val tail = text.substring(end, minOf(text.length, end + TAIL_CHARS))
            sentenceStart = tail.isNotEmpty() && tail.trimStart().take(1) in SENTENCE_ENDS
        }
        return terms to entities
    }

    private fun roster(turns: List<Pair<String, String>>): List<String> {
        val talk = LinkedHashMap<String, Int>()
        turns.filter { it.first.isNotEmpty() }.forEach { (speaker, text) ->
            talk.merge(speaker, TextRules.splitWords(text).size, Int::plus)
        }
        return talk.entries.sortedByDescending { it.value }.take(MAX_ROSTER).map { it.key }
    }

    private fun line(speaker: String, text: String) = if (speaker.isNotEmpty()) "$speaker: $text" else text

    /** The sketch under construction: lines are taken only while their cost fits the budget. */
    private class Budget(val budget: Int) {
        var used = HEADER_RESERVE
        fun take(line: String, into: MutableList<String>): Boolean {
            val c = cost(line + "\n")
            if (used + c > budget) return false
            into += line
            used += c
            return true
        }
        val left: Int get() = budget - used
    }

    /** A sketch of [transcript] costing at most `min(maxTokens, 800)`, or empty when there is nothing to show. */
    fun build(transcript: String, maxTokens: Int = DEFAULT_TOKENS): String {
        val budget = Budget(maxOf(MIN_BUDGET, minOf(maxTokens, HARD_CAP)))
        val turns = turns(transcript)
        if (turns.isEmpty()) return ""
        val rosterLines = ArrayList<String>()
        val names = roster(turns).map { clip(it, ROSTER_NAME_TOKENS) }.toMutableList()
        while (names.isNotEmpty() && !budget.take("Speakers: " + names.joinToString(", "), rosterLines)) {
            names.removeAt(names.size - 1)
        }
        val perTurn = maxOf(MIN_PER_TURN, minOf(PER_TURN_TOKENS, budget.budget / PER_TURN_DIVISOR))
        val clipped = { i: Int -> line(turns[i].first, clip(turns[i].second, perTurn)) }
        val (opening, closing) = edges(turns, budget.left, clipped)
        val analysed = turns.map { turnTerms(it.second) }
        val middle = rankMiddle(analysed, (opening.lastOrNull() ?: -1) + 1, closing.firstOrNull() ?: turns.size)
        val chosenOpen = ArrayList<String>().also { out -> opening.forEach { budget.take(clipped(it), out) } }
        val chosenClose = ArrayList<String>().also { out -> closing.forEach { budget.take(clipped(it), out) } }
        val picked = pickMiddle(middle, analysed, budget, clipped)
        // Removal order when the sketch must shrink: highlights first, then closing, then opening.
        val sections = listOf(OPENING to chosenOpen, HIGHLIGHTS to picked, CLOSING to chosenClose)
        var sketch = assemble(rosterLines, sections)
        // Headers were reserved up front; this is the hard guarantee if the estimate ever disagrees.
        while (cost(sketch) > budget.budget) {
            val shrinkable = listOf(picked, chosenClose, chosenOpen).firstOrNull { it.isNotEmpty() } ?: break
            shrinkable.removeAt(shrinkable.size - 1)
            sketch = assemble(rosterLines, sections)
        }
        return if (cost(sketch) <= budget.budget) sketch else ""
    }

    private fun assemble(roster: List<String>, sections: List<Pair<String, List<String>>>): String = buildList {
        addAll(roster)
        for ((header, section) in sections) {
            if (section.isNotEmpty()) {
                add(header)
                addAll(section)
            }
        }
    }.joinToString("\n")

    /** Opening: the first substantive turns; closing: the last ones, never overlapping the opening. */
    private fun edges(
        turns: List<Pair<String, String>>,
        remaining: Int,
        clipped: (Int) -> String
    ): Pair<List<Int>, List<Int>> {
        fun substantive(i: Int) = TextRules.splitWords(turns[i].second).size >= SUBSTANTIVE_WORDS
        val first = (0 until minOf(turns.size, EDGE_TURNS)).filter(::substantive)
        val opening = fitting(first, (remaining * OPENING_SHARE).toInt(), clipped)
        val floor = maxOf(opening.lastOrNull() ?: -1, turns.size - EDGE_TURNS - 1)
        val last = (turns.size - 1 downTo floor + 1).filter(::substantive)
        val closing = fitting(last, (remaining * CLOSING_SHARE).toInt(), clipped)
        return opening to closing.reversed()
    }

    /** The leading [candidates] whose clipped lines fit [budget] together. */
    private fun fitting(candidates: List<Int>, budget: Int, clipped: (Int) -> String): List<Int> {
        val chosen = ArrayList<Int>()
        var spent = 0
        for (i in candidates) {
            val c = cost(clipped(i) + "\n")
            if (spent + c > budget) break
            chosen += i
            spent += c
        }
        return chosen
    }

    /** Middle turns ranked by salient terms (frequent in the meeting, not in every turn) and named entities. */
    private fun rankMiddle(analysed: List<Pair<List<String>, Int>>, lo: Int, hi: Int): List<Int> {
        val df = HashMap<String, Int>()
        val cf = HashMap<String, Int>()
        for ((terms, _) in analysed) {
            terms.forEach { cf.merge(it, 1, Int::plus) }
            terms.toSet().forEach { df.merge(it, 1, Int::plus) }
        }
        val n = analysed.size
        val weight = cf.mapValues { (term, count) -> ln1p(count.toDouble()) * ln((1.0 + n) / (1 + df.getValue(term)) + 1) }
        return (lo until hi).mapNotNull { i ->
            val (terms, entities) = analysed[i]
            val distinct = terms.toSet()
            if (distinct.size < MIN_TERMS) return@mapNotNull null
            val score = distinct.sumOf { weight.getValue(it) } / sqrt(terms.size + 1.0) *
                (1.0 + minOf(1.0, entities.toDouble() / maxOf(1, terms.size)))
            -score to i
        }.sortedWith(compareBy({ it.first }, { it.second })).map { it.second }
    }

    /** Ranked middle turns that add new terms first; mostly-repeating turns only with budget to spare. */
    private fun pickMiddle(
        ranked: List<Int>,
        analysed: List<Pair<List<String>, Int>>,
        budget: Budget,
        clipped: (Int) -> String,
    ): MutableList<String> {
        val covered = HashSet<String>()
        val picked = ArrayList<Pair<Int, String>>()
        val repeats = ArrayList<Int>()
        val sink = ArrayList<String>()
        for (i in ranked) {
            if (budget.left < MIN_LEFT) break
            val distinct = analysed[i].first.toSet()
            if (covered.isNotEmpty() && distinct.count { it in covered } > REPEAT_SHARE * distinct.size) {
                repeats += i
            } else if (budget.take(clipped(i), sink)) {
                picked += i to clipped(i)
                covered += distinct
            }
        }
        for (i in repeats) {
            if (budget.left < MIN_LEFT) break
            if (budget.take(clipped(i), sink)) picked += i to clipped(i)
        }
        return picked.sortedBy { it.first }.mapTo(ArrayList()) { it.second }
    }
}
