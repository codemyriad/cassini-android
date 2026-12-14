package io.codemyriad.cassini.core.llm

import io.codemyriad.cassini.core.llm.TextRules.ALNUM
import io.codemyriad.cassini.core.llm.TextRules.B
import kotlin.math.ln
import io.codemyriad.cassini.core.llm.TextRules.WORD_CHAR as W

/** Required content (decisions, reversals, questions, owners, dates) alone exceeds the token budget. */
class BudgetExceededException(val estimatedTokens: Int, val tokenBudget: Int) :
    IllegalArgumentException("Required content needs $estimatedTokens estimated tokens (budget $tokenBudget)")

/**
 * Deterministic pre-inference compression, a port of `cassini-summary-llm` `bin/transcript_compress.py`. It runs only
 * when a transcript exceeds the safe context budget. Decision, reversal and cancellation turns, questions, dates and
 * owners are protected: when they alone overflow, [compress] throws [BudgetExceededException] instead of dropping
 * them. Linear in the transcript apart from one sort of the optional turns.
 */
@Suppress("TooManyFunctions") // one port of the reference compressor, kept together for parity review
object TranscriptCompressor {
    /** Decision-protection keywords cover English and Italian only; other languages refuse to drop content. */
    val SUPPORTED_LANGUAGES = setOf("en", "it")

    private const val HEAD_SHARE = 0.7
    private const val TRIM_MARKER_SLACK = 8
    private const val MICRO_TURN_WORDS = 12

    private val LABEL = Regex(
        "^(\\[(?:\\d+:)?\\d{1,2}:\\d{2}\\]\\s*)?([${ALNUM}_'’-]{1,40}(?: [A-ZÀ-Þ0-9][${ALNUM}_'’-]{0,39}){0,2}):[ \\t]+",
    )
    private val STUTTER = Regex(
        "$B(i think|we should|i mean|we need to|i|we|the|um|uh)(?:,?[ \\t]+\\1$B)+",
        RegexOption.IGNORE_CASE,
    )
    private val INLINE_FILLER = Regex("$B(?:um+|uh+(?![- ]huh$B)|erm)$B,?[ \\t]*", RegexOption.IGNORE_CASE)
    private val PARENTHETICAL = Regex(",[ \\t]*you know,[ \\t]*", RegexOption.IGNORE_CASE)
    private val FILLERS = setOf("um", "uh", "erm", "hmm", "uh huh", "mm hmm", "mhm")
    private val SMALL_TALK = setOf(
        "hello", "hi", "hi everyone", "hello everyone", "good morning", "good afternoon", "thanks everyone", "see you",
        "bye", "goodbye",
    )
    private val EDGE_CHAT = SMALL_TALK + FILLERS
    private val QUESTION = Regex(
        "^(?:do|does|did|can|could|would|should|will|are|is|have|has|who|what|when|where|why|how)$B",
        RegexOption.IGNORE_CASE,
    )
    private val STRONG = Regex(
        "[?？]|$B(?:decid$W*|decision$W*|agreed?|approv$W*|reject$W*|commit$W*|" +
            "cancel$W*|abort$W*|revert$W*|rollback|roll back|revers$W*|postpon$W*|delay$W*|" +
            "defer$W*|scrapp$W*|call(?:ed)? off|hold off|is off|" +
            "action|owner|deadline|due|assign$W*|today|tomorrow|yesterday|next week|" +
            "monday|tuesday|wednesday|thursday|friday|saturday|sunday|" +
            "january|february|april|june|july|august|september|october|november|december|" +
            "(?:may|march) \\d{1,2}|\\d{1,2} (?:may|march)|\\d{1,4}[-/]\\d{1,2}|" +
            "deciso|decisione|concordato|approvato|annull$W*|rimand$W*|sospes$W*|" +
            "scadenza|responsabile|entro|domani|" +
            "lunedì|martedì|mercoledì|giovedì|venerdì|sabato|domenica)$B",
        RegexOption.IGNORE_CASE,
    )
    private val WEAK = Regex(
        "\\d|$B(?:will|shall|must|may|please|promise$W*|need to|going to|let['’]s)$B|['’]ll$B",
        RegexOption.IGNORE_CASE,
    )
    private val REPLIES = setOf(
        "yes", "no", "yep", "nope", "yeah", "sure", "okay", "ok", "right", "absolutely", "agreed", "correct",
        "uh huh", "mm hmm", "mhm", "sì", "certo",
    )

    private data class Turn(
        val index: Int,
        val prefix: String,
        val speaker: String,
        val body: String,
        val protected: Boolean = false,
        val preferred: Boolean = false,
        val replyToPrevious: Boolean = false,
    ) {
        fun render() = prefix + body
    }

    /**
     * [text] when it already fits [tokenBudget]; otherwise the protection-aware compression for English and Italian.
     * Other languages throw [BudgetExceededException] rather than risk dropping native-language decisions.
     */
    fun fit(text: String, tokenBudget: Int, counter: TokenCounter, language: String): String {
        val estimated = counter.count(text)
        if (estimated <= tokenBudget) return text
        if (tokenBudget < 1 || language !in SUPPORTED_LANGUAGES) throw BudgetExceededException(estimated, tokenBudget)
        val compressed = compress(text, tokenBudget, counter).trim()
        // Only a single oversized unprotected turn compresses to nothing; bounding it is safe.
        return compressed.ifEmpty { trimToBudget(text, tokenBudget, counter) }
    }

    /** Fillers and edge small talk removed; optional turns dropped by TF-IDF salience until [tokenBudget] fits. */
    fun compress(text: String, tokenBudget: Int, counter: TokenCounter, trimSmallTalk: Boolean = true): String {
        require(tokenBudget >= 1) { "token budget must be positive" }
        val turns = clean(parse(text), trimSmallTalk)
        var result = mergeMicroTurns(turns)
        if (counter.count(result) > tokenBudget) {
            result = mergeMicroTurns(selectSalient(turns, tokenBudget, counter))
            val size = counter.count(result)
            if (size > tokenBudget) throw BudgetExceededException(size, tokenBudget)
        }
        return result
    }

    /**
     * Deterministic head (70%) and tail (30%) trim with an omission marker, the largest that fits [maxTokens]; a
     * prefix only when even the marker does not fit. Binary search: O(n log n) counting.
     */
    fun trimToBudget(text: String, maxTokens: Int, counter: TokenCounter): String = when {
        maxTokens <= 0 -> ""
        counter.count(text) <= maxTokens -> text
        else -> largestFitting(text, maxTokens, counter)
    }

    private fun largestFitting(text: String, maxTokens: Int, counter: TokenCounter): String {
        val marker = "\n\n[... middle omitted to fit context budget ...]\n\n"
        val prefixOnly = maxTokens <= counter.count(marker) + TRIM_MARKER_SLACK
        var lo = 0
        var hi = text.length
        var best = ""
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            val candidate = if (prefixOnly) {
                text.substring(0, TextRules.safeCut(text, mid))
            } else {
                headAndTail(text, mid, marker)
            }
            if (counter.count(candidate) <= maxTokens) {
                best = candidate
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return best.trim()
    }

    private fun headAndTail(text: String, length: Int, marker: String): String {
        val headLength = (length * HEAD_SHARE).toInt()
        val tailLength = length - headLength
        val head = text.substring(0, TextRules.safeCut(text, headLength)).trimEnd()
        if (tailLength <= 0) return head
        val tail = text.substring(TextRules.safeCut(text, text.length - tailLength)).trimStart()
        return head + marker + tail
    }

    /** Keeps continuations with their attribution; multi-line and unlabeled blocks stay opaque (protected). */
    private fun parse(text: String): List<Turn> {
        val lines = TextRules.splitLines(text)
        val turns = ArrayList<Turn>()
        var start = 0
        while (start < lines.size) {
            val label = LABEL.find(lines[start])
            var end = start + 1
            while (end < lines.size && LABEL.find(lines[end]) == null) end++
            val prefix = label?.value.orEmpty()
            val body = (listOf(lines[start].substring(prefix.length)) + lines.subList(start + 1, end)).joinToString(
                "\n"
            )
            turns += Turn(turns.size, prefix, label?.groupValues?.get(2).orEmpty(), body, label == null || end > start + 1)
            start = end
        }
        return turns
    }

    private fun phrase(body: String): String = TextRules.WORD.findAll(
        TextRules.fold(body)
    ).joinToString(" ") { it.value }

    /** Marks exchanges against the original adjacency before deleting any turn. */
    private fun clean(turns: List<Turn>, trimSmallTalk: Boolean): List<Turn> {
        val marked = ArrayList<Turn>(turns.size)
        val phrases = ArrayList<String>(turns.size)
        var previousCue = false
        for (turn in turns) {
            var body = turn.body
            if (!turn.protected) {
                body = STUTTER.replace(body, "$1")
                val cleaned = INLINE_FILLER.replace(PARENTHETICAL.replace(body, ", "), "").trim()
                // A standalone hesitation stays until its exchange is classified.
                if (TextRules.WORD.containsMatchIn(cleaned)) body = cleaned
            }
            val phrase = phrase(body)
            phrases += phrase
            val strong = STRONG.containsMatchIn(body) || QUESTION.containsMatchIn(body)
            val preferred = WEAK.containsMatchIn(body)
            val reply = previousCue && phrase in REPLIES
            marked += turn.copy(body = body, protected = turn.protected || strong, preferred = preferred, replyToPrevious = reply)
            previousCue = strong || preferred
        }
        val edges = if (trimSmallTalk) edgeChat(marked, phrases) else emptySet()
        return marked.filterIndexed { i, turn ->
            turn.protected || turn.replyToPrevious || (i !in edges && phrases[i] !in FILLERS)
        }
    }

    /** Leading and trailing greetings and fillers, up to the first turn that matters from each end. */
    private fun edgeChat(marked: List<Turn>, phrases: List<String>): Set<Int> {
        val edges = HashSet<Int>()
        for (indices in listOf(marked.indices, marked.indices.reversed())) {
            for (i in indices) {
                if (marked[i].protected || marked[i].replyToPrevious || phrases[i] !in EDGE_CHAT) break
                edges += i
            }
        }
        return edges
    }

    private class Group(val turns: List<Int>, val tokens: Int, val preferred: Boolean, val score: Double)

    /** Ranks optional turns (with their replies) by mean TF-IDF, keeps what fits, then restores source order. */
    private fun selectSalient(turns: List<Turn>, tokenBudget: Int, counter: TokenCounter): List<Turn> {
        val terms = turns.map { turn ->
            TextRules.WORD.findAll(TextRules.fold(turn.body)).groupingBy { it.value }.eachCount()
        }
        val frequency = HashMap<String, Int>()
        terms.forEach { counts -> counts.keys.forEach { frequency.merge(it, 1, Int::plus) } }
        val idf = frequency.mapValues { (_, n) -> 1 + ln((1.0 + turns.size) / (1 + n)) }
        val groups = ArrayList<MutableList<Int>>()
        turns.forEachIndexed { i, turn ->
            if (turn.replyToPrevious && groups.isNotEmpty()) groups.last() += i else groups += mutableListOf(i)
        }
        val kept = BooleanArray(turns.size)
        var used = 0
        val optional = ArrayList<Group>()
        for (group in groups) {
            val tokens = counter.count(group.joinToString("\n", postfix = "\n") { turns[it].render() })
            if (group.any { turns[it].protected }) {
                group.forEach { kept[it] = true }
                used += tokens
            } else {
                val counts = terms[group.first()]
                val score = counts.entries.sumOf { (word, n) -> n * idf.getValue(word) } / maxOf(1, counts.values.sum())
                optional += Group(group, tokens, turns[group.first()].preferred, score)
            }
        }
        val ranked = optional.sortedWith(compareBy<Group>({ !it.preferred }, { -it.score }, { it.turns.first() }))
        for (group in ranked) {
            if (used + group.tokens <= tokenBudget) {
                group.turns.forEach { kept[it] = true }
                used += group.tokens
            }
        }
        return turns.filterIndexed { i, _ -> kept[i] }
    }

    /** Joins adjacent short turns of one speaker under the first one's timestamp, in source order. */
    private fun mergeMicroTurns(turns: List<Turn>): String {
        val lines = ArrayList<MutableList<String>>()
        var previous: Turn? = null
        for (turn in turns) {
            val micro = turn.speaker.isNotEmpty() && '\n' !in turn.body && TextRules.splitWords(turn.body).size <= MICRO_TURN_WORDS
            val before = previous
            val continues = before != null && before.speaker == turn.speaker && before.index + 1 == turn.index
            if (micro && continues) {
                lines.last() += turn.body
            } else {
                lines += mutableListOf(turn.render())
            }
            previous = if (micro) turn else null
        }
        return lines.joinToString("\n") { it.joinToString(" ") }
    }
}
