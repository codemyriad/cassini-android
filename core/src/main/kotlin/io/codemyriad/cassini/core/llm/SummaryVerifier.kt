package io.codemyriad.cassini.core.llm

/** The verifier's verdict: [reasons] lists every failure, empty when [ok]. */
data class SummaryVerification(
    val missingHeadings: List<String>,
    val outOfOrder: Boolean,
    val truncated: Boolean,
    val degenerateLoop: String?,
    val placeholdersEchoed: Boolean,
    val reasons: List<String>,
) {
    val ok: Boolean get() = reasons.isEmpty()
}

/**
 * Model-output sanitizer and the zero-overhead 7-heading verifier (`contract/LOCAL-LLM-TIERS.md` §3): headings
 * present once and in order with non-empty bodies, no truncation, no degenerate repetition loop and no echoed
 * template placeholder.
 */
object SummaryVerifier {
    private const val MIN_LOOP_LINE = 24
    private const val LOOP_LINE_REPEATS = 4
    private const val MIN_SPAN = 4
    private const val MAX_SPAN = 24
    private const val SPAN_REPEATS = 3
    private const val MIN_LENGTH = 80

    private const val OPTS = "(?is)"
    private const val REASONING_OPENER =
        "(?:\\[Start thinking\\]|<think>|<\\|thought\\|>|(?:<\\|message_model\\|>)?<\\|content_thinking\\|>)"
    private val ANSI = Regex("\u001b\\[[0-9;]*[A-Za-z]")
    private val CLOSED_REASONING = listOf(
        Regex("$OPTS\\[Start thinking\\].*?\\[End thinking\\]\\s*"),
        Regex("$OPTS<think>.*?</think>\\s*"),
        Regex("$OPTS<\\|thought\\|>.*?<\\|/thought\\|>\\s*"),
        Regex(
            "(?s)(?:<\\|message_model\\|>)?<\\|content_thinking\\|>.*?(?:<\\|end_message\\|>|<\\|content_text\\|>)\\s*"
        ),
    )
    private val UNCLOSED_REASONING = Regex("$OPTS$REASONING_OPENER.*$")
    private val CHANNEL_MARKERS =
        Regex("<\\|(?:message_model|content_text|end_message|content_model_end_sampling)\\|>\\s*")
    private val THINK_BLOCK = Regex("$OPTS<(?:think|thought)>.*?</(?:think|thought)>")
    private val UNCLOSED_THINK = Regex("$OPTS<(?:think|thought)>.*")
    private val FENCE_START = Regex("(?i)^\\s*```(?:markdown|md|json)?\\s*\\n?")
    private val FENCE_END = Regex("\\n?\\s*```\\s*$")
    private val SUMMARY_START = Regex("(?:^|\\n)(# Meeting Summary[ \\t]*(?:\\n|$))")
    private val HEADING_LINE = Regex("^\\s*(#{1,6}\\s+.+?)\\s*$")
    private val PLACEHOLDER = Regex(
        "(?i)^(?:- (?:Point|Decision|Question) \\d+" +
            "|- \\[ \\] Owner - action item, due date if known" +
            "|One short paragraph covering the purpose of the meeting, the main outcome, and the current status\\." +
            "|One short paragraph describing the most likely immediate follow-up\\.)$",
    )

    /**
     * Strips reasoning blocks (`<think>`, `<thought>`, `[Start thinking]`, Gemma channel markers, an unclosed trace
     * cut by the token limit) and one outer code fence.
     */
    fun stripReasoningAndFences(raw: String): String {
        var text = ANSI.replace(raw.replace("\r\n", "\n").replace('\r', '\n'), "")
        for (pattern in CLOSED_REASONING) text = pattern.replace(text, "")
        text = UNCLOSED_REASONING.replace(text, "")
        text = CHANNEL_MARKERS.replace(text, "")
        text = THINK_BLOCK.replace(text.trim(), "")
        text = UNCLOSED_THINK.replace(text, "").trim()
        if (FENCE_START.containsMatchIn(text)) {
            text = FENCE_START.replaceFirst(text, "")
            text = FENCE_END.replaceFirst(text, "")
        }
        return text.trim()
    }

    /** Reasoning and fences removed, then any preamble before a standalone `# Meeting Summary` line. */
    fun sanitize(raw: String): String {
        var text = stripReasoningAndFences(raw)
        val start = SUMMARY_START.find(text)?.groups?.get(1)?.range?.first
        if (start != null) {
            text = text.substring(start)
        } else {
            val index = text.indexOf(SummaryPrompt.REQUIRED_HEADINGS.first())
            if (index > 0) text = text.substring(index)
        }
        return text.trim()
    }

    /**
     * A degenerate loop: 4+ identical non-trivial lines (>= 24 characters, never blank lines, headings or the `None.`
     * marker), or a 4–24 word span repeated 3+ times back to back. Null when there is none.
     */
    fun repetitionLoop(text: String): String? = repeatedLine(text) ?: repeatedSpan(text)

    private fun repeatedLine(text: String): String? {
        val counts = HashMap<String, Int>()
        val candidates = TextRules.splitLines(text).asSequence()
            .map { it.trim() }
            .filter { TextRules.codePoints(it) >= MIN_LOOP_LINE && !it.startsWith("#") }
            .map { TextRules.collapse(TextRules.fold(it)) }
            .filter { it != "none." }
        val seen = candidates.map { line -> counts.merge(line, 1, Int::plus) ?: 1 }.firstOrNull { it >= LOOP_LINE_REPEATS }
        return seen?.let { "repeated line ${it}x" }
    }

    private fun repeatedSpan(text: String): String? {
        val words = TextRules.ALNUM_RUN.findAll(text).map { TextRules.fold(it.value) }.toList()
        val maxSpan = minOf(MAX_SPAN, words.size / SPAN_REPEATS)
        val span = (MIN_SPAN..maxSpan).firstOrNull { span ->
            (0..words.size - span * SPAN_REPEATS).any { i -> repeatsAt(words, i, span) }
        }
        return span?.let { "consecutive $it-word repetition loop (3x+)" }
    }

    private fun repeatsAt(words: List<String>, start: Int, span: Int): Boolean =
        (0 until span).all { k -> words[start + k] == words[start + span + k] && words[start + k] == words[start + 2 * span + k] }

    /** The contract verifier. [finishReason] `length` means the output was truncated. */
    fun verify(summary: String, finishReason: String = "stop"): SummaryVerification {
        val truncated = finishReason == LlmCompletion.FINISH_LENGTH
        val lines = TextRules.splitLines(summary)
        val structure = Structure(lines)
        val loop = repetitionLoop(summary)
        val placeholders = lines.any { PLACEHOLDER.matches(it.trim()) }
        val reasons = buildList {
            if (truncated) add("finish_reason=length (output truncated)")
            addAll(structure.problems(summary))
            loop?.let { add("degenerate loop: $it") }
            if (placeholders) add("template placeholders echoed")
        }
        return SummaryVerification(structure.missing, structure.outOfOrder, truncated, loop, placeholders, reasons)
    }

    /** The 7 headings: missing, duplicated or out of order, then the section bodies once the headings are sound. */
    private class Structure(private val lines: List<String>) {
        private val found = lines.mapIndexedNotNull { index, line -> heading(line)?.let { it to index } }
        private val names = found.map { it.first }
        private val first: Map<String, Int> = found.reversed().toMap() // the first index of each heading wins
        val missing = SummaryPrompt.REQUIRED_HEADINGS.filter { it !in names }
        val duplicates = SummaryPrompt.REQUIRED_HEADINGS.filter { heading -> names.count { it == heading } > 1 }
        val outOfOrder = outOfOrder(first)

        fun problems(summary: String): List<String> = buildList {
            if (missing.isNotEmpty()) add("missing headings: ${missing.joinToString(", ")}")
            if (duplicates.isNotEmpty()) add("duplicate headings: ${duplicates.joinToString(", ")}")
            if (outOfOrder) add("required headings out of order")
            val body = when {
                missing.isEmpty() && duplicates.isEmpty() && !outOfOrder -> sectionProblem(lines, first)
                summary.trim().length < MIN_LENGTH -> "summary too short (<80 chars)"
                else -> null
            }
            if (body != null) add(body)
        }
    }

    /** Whether the first occurrences of the present headings break the required order. */
    private fun outOfOrder(first: Map<String, Int>): Boolean = SummaryPrompt.REQUIRED_HEADINGS
        .filter { it in first }
        .zipWithNext()
        .any { (a, b) -> first.getValue(a) > first.getValue(b) }

    /** The required heading on [line], whitespace-normalized, or null. */
    private fun heading(line: String): String? =
        HEADING_LINE.find(line)
            ?.let { TextRules.collapse(it.groupValues[1]) }
            ?.takeIf { it in SummaryPrompt.REQUIRED_HEADINGS }

    /** Every section body must be non-empty, and at least one must say more than `None.`. */
    private fun sectionProblem(lines: List<String>, first: Map<String, Int>): String? {
        val sections = SummaryPrompt.REQUIRED_HEADINGS.drop(1)
        val empty = ArrayList<String>()
        var substantive = 0
        sections.forEachIndexed { i, heading ->
            val end = sections.getOrNull(i + 1)?.let(first::getValue) ?: lines.size
            val body = lines.subList(first.getValue(heading) + 1, end).joinToString("\n").trim()
            when {
                body.isEmpty() -> empty += heading
                TextRules.fold(body).trimEnd('.') != "none" -> substantive++
            }
        }
        return when {
            empty.isNotEmpty() -> "empty sections: ${empty.joinToString(", ")}"
            substantive == 0 -> "all sections are 'None.' with no summary content"
            else -> null
        }
    }
}
