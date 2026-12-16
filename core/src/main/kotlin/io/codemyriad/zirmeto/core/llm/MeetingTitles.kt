package io.codemyriad.zirmeto.core.llm

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Stage 2's result. [refined] is null when no candidate passed validation and there was no instant title: the app
 * then keeps its own localized default name (never an English "Untitled Meeting").
 */
data class TitleResult(
    val instant: String?,
    val refined: String?,
    val candidates: List<String>,
)

/** Parsed fields of a refined-title JSON or plain-text reply. */
data class ParsedTitleReply(
    val candidates: List<String>,
    val bestTitle: String,
)

/**
 * 2-stage progressive titles (`contract/LOCAL-LLM-TIERS.md` §4, Wave 10 `title-v2-hybrid`). Stage 1 ([instant]) names
 * the meeting from the opening sketch before the summary finishes, so the UI never shows a generic placeholder; it is
 * optional and its failure never blocks the summary. Stage 2 ([refine]) sends the verified summary plus a compact
 * opening/closing transcript anchor, asks for 3 grounded candidates plus `best_title`, and honors a valid sanitized
 * `best_title` before falling back to the most specific valid candidate in the transcript's language.
 */
@Suppress("TooManyFunctions") // both title stages and their reply parsing, kept together for parity review
object MeetingTitles {
    const val TITLE_ANCHOR_MAX_CHARS = 1200
    internal const val TITLE_ANCHOR_HEADER = "\n\nTranscript excerpt (opening and closing):\n"
    internal const val TITLE_ANCHOR_GAP = "\n[...]\n"

    private const val INSTANT_MAX_TOKENS = 96
    private const val REFINED_MAX_TOKENS = 160
    private const val SUMMARY_CHARS = 4500
    private const val MAX_FALLBACK_CANDIDATES = 5
    private const val CANDIDATES = 3
    private const val TITLE_ANCHOR_MIN_CLIP = 24
    private const val ANCHOR_WINDOW_MULTIPLIER = 4
    private const val ANCHOR_BUDGET_DIVISOR = 3
    private val NOT_PLAIN_TITLE = listOf("{", "[", "```")
    private val TIMESTAMP_PREFIX = Regex("^\\s*\\[\\d{1,2}:\\d{2}(?::\\d{2})?\\]\\s*")

    /** Constant across meetings so a prompt cache keeps the prefix warm (fast_title `SYSTEM_PROMPT`). */
    val INSTANT_SYSTEM_PROMPT = """
        You name meetings from a short transcript sketch.
        Write exactly 3 distinct titles, each 3 to 7 words, in the language given at the end of the sketch.
        Each title must name the concrete subject: the project, product, problem, decision, customer or event discussed.
        Never write generic titles such as "Weekly Sync", "Team Meeting", "Daily Standup", "Project Update", "Meeting Summary" or "Riunione settimanale".
        No dates, no names of weekdays, no quotes, no emoji, no markdown, no trailing period, no "Title:" prefix.
        Then copy the most specific of the 3 titles into best_title.
        Reply with JSON only: {"title_candidates": ["...", "...", "..."], "best_title": "..."}
    """.trimIndent()

    /** The Stage 2 `response_format`: 3 string candidates plus the model's chosen `best_title`. */
    val TITLE_SCHEMA: String = JSONObject()
        .put("type", "json_schema")
        .put(
            "json_schema",
            JSONObject()
                .put("name", "meeting_titles")
                .put("strict", true)
                .put(
                    "schema",
                    JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "candidates",
                                    JSONObject().put("type", "array").put("items", JSONObject().put("type", "string"))
                                        .put("minItems", CANDIDATES).put("maxItems", CANDIDATES),
                                )
                                .put("best_title", JSONObject().put("type", "string")),
                        )
                        .put("required", JSONArray().put("candidates").put("best_title"))
                        .put("additionalProperties", false),
                ),
        )
        .toString()

    fun instantMessages(sketch: String, language: String?): List<LlmMessage> {
        val target = TranscriptText.languageName(language)
            ?: TranscriptText.languageName(TranscriptText.detectLanguage(sketch))
            ?: "the main language of the transcript"
        return listOf(
            LlmMessage.system(INSTANT_SYSTEM_PROMPT),
            LlmMessage.user("Transcript sketch:\n$sketch\n\nTitle language: $target")
        )
    }

    fun refinedSystemPrompt(languageName: String): String =
        "You write short, faithful meeting titles. Return JSON only, matching " +
            "{\"candidates\": [\"...\", \"...\", \"...\"], \"best_title\": \"...\"}: 3 distinct candidate " +
            "titles in $languageName, then copy the single most specific and " +
            "faithful candidate into best_title. Each title must be 3-7 words (or <= 24 " +
            "characters for CJK). Strictly use only concrete topics, projects, products, " +
            "people or decisions explicitly stated in the summary or transcript excerpt. " +
            "Never invent names, dates or numbers, and never claim a decision was made if " +
            "it was only discussed. Prefer the main recurring topic or deliverable over a " +
            "side remark. Avoid generic fillers like 'Meeting Summary', 'Weekly Sync', " +
            "'Team Discussion' or 'Update'. Plain text only: no quotes, emoji or Markdown."

    /**
     * Compact opening + closing transcript excerpt (`<= maxChars` chars) for the refined-title prompt.
     * Exact product and feature names often survive only in the transcript, so the refined title sees them next to
     * the summary. Only bounded head/tail windows are scanned so cost stays constant on 11-hour transcripts.
     */
    fun buildTitleAnchor(transcript: String, maxChars: Int = TITLE_ANCHOR_MAX_CHARS): String {
        if (maxChars <= 0 || transcript.isEmpty()) return ""
        val window = maxChars.toLong() * ANCHOR_WINDOW_MULTIPLIER
        val whole = if (transcript.length.toLong() <= window + window) anchorLines(transcript) else null
        val joined = whole?.joinToString("\n")
        return when {
            joined != null && joined.length <= maxChars -> joined
            maxChars <= TITLE_ANCHOR_GAP.length -> ""
            else -> {
                val span = window.toInt()
                val headLines = whole ?: anchorLines(transcript.substring(0, TextRules.safeCut(transcript, span)))
                val tailLines = whole ?: anchorLines(safeTailSubstring(transcript, span))
                val bodyBudget = maxChars - TITLE_ANCHOR_GAP.length
                val head = takeAnchorLines(headLines, bodyBudget / 2, fromEnd = false).joinToString("\n")
                val tail = takeAnchorLines(tailLines, bodyBudget - head.length, fromEnd = true).joinToString("\n")
                listOf(head, tail).filter(String::isNotEmpty).joinToString(TITLE_ANCHOR_GAP)
            }
        }
    }

    /**
     * Stage 1: one short request at temperature 0 with reasoning off. Null when the reply was truncated, empty or held
     * no acceptable title; raw JSON is never promoted to a title.
     */
    fun instant(backend: LlmBackend, compiled: CompiledTranscript, ctxSize: Int): String? =
        sketchTitle(backend, compiled.text, compiled.language, compiled.speakers, ctxSize)

    /** Refine a local recurring-topic draft without compiling a summary prompt or tokenizing the full meeting. */
    fun titleOnly(backend: LlmBackend, text: String, ctxSize: Int): String? =
        sketchTitle(backend, text, TranscriptText.detectLanguage(text), TranscriptText.speakers(text), ctxSize)

    private fun sketchTitle(backend: LlmBackend, text: String, language: String?, speakers: List<String>, ctxSize: Int): String? {
        val counter = TokenCounter.of(backend)
        val output = INSTANT_MAX_TOKENS + backend.effectiveThinkingBudget(0).coerceAtLeast(0)
        val fixed = instantMessages("", language).sumOf { counter.count(it.content) } + SummaryPrompt.FRAMING_TOKENS
        val available = ctxSize - output - fixed
        if (available <= 0) {
            throw ContextBudgetException(
                "Insufficient context budget for instant title: ctx_size=$ctxSize, output=$output, fixed=$fixed"
            )
        }
        val sketch = TranscriptCompressor.trimToBudget(TitleSketch.build(text), available, counter)
        val reply = backend.complete(LlmRequest(instantMessages(sketch, language), output, 0.0, 0))
        return if (reply.truncated) null else instantTitle(reply.content, speakers)
    }

    /** The Stage 1 title in a reply: the validated JSON pick, else the best candidate, else a bare plain-text title. */
    internal fun instantTitle(content: String, speakers: List<String>): String? {
        val cleaned = SummaryVerifier.stripReasoningAndFences(content)
        val parsed = parseReply(cleaned)
        val best = parsed?.opt("best_title") as? String
        val candidates = parsed?.optJSONArray("title_candidates").strings()
        val fallback = listOfNotNull(best) + candidates
        val bare = cleaned.isNotEmpty() && fallback.isEmpty() && NOT_PLAIN_TITLE.none { cleaned.trimStart().startsWith(it) }
        return TitleRules.selectFastTitle(best, candidates, speakers)
            ?: TitleRules.pickBest(if (bare) listOf(cleaned) else fallback, speakers)
    }

    /**
     * Stage 2: 3 candidates + `best_title` from the verified [summary] and an opening/closing transcript anchor
     * (JSON schema, with legacy candidate-only and plain-text fallbacks). Honors a valid sanitized `best_title`,
     * else picks the most specific candidate, else falls back to [instant].
     */
    fun refine(
        backend: LlmBackend,
        compiled: CompiledTranscript,
        summary: String,
        ctxSize: Int,
        instant: String? = null
    ): TitleResult {
        val counter = TokenCounter.of(backend)
        val system = refinedSystemPrompt(compiled.languageName)
        val output = REFINED_MAX_TOKENS + backend.effectiveThinkingBudget(0).coerceAtLeast(0)
        val prefix = "Speakers: ${compiled.speakers.joinToString(", ").ifEmpty { "Unknown" }}\n\nSummary:\n"
        val fixed = counter.count(system) + counter.count(prefix) +
            counter.count(TITLE_ANCHOR_HEADER) + SummaryPrompt.FRAMING_TOKENS
        val available = ctxSize - output - fixed
        if (available <= 0) {
            throw ContextBudgetException(
                "Insufficient context budget for refined title: ctx_size=$ctxSize, output=$output, fixed=$fixed"
            )
        }
        val anchor = buildTitleAnchor(compiled.text)
        val boundedAnchor = if (anchor.isNotEmpty()) {
            TranscriptCompressor.trimToBudget(
                anchor,
                minOf(counter.count(anchor), available / ANCHOR_BUDGET_DIVISOR),
                counter,
            )
        } else {
            ""
        }
        val summaryBudget = available - if (boundedAnchor.isNotEmpty()) counter.count(boundedAnchor) else 0
        val head = summary.substring(0, TextRules.safeCut(summary, summary.offsetByCodePointsOrEnd(SUMMARY_CHARS)))
        val boundedSummary = TranscriptCompressor.trimToBudget(head, summaryBudget, counter)
        val userContent = buildString {
            append(prefix)
            append(boundedSummary)
            if (boundedAnchor.isNotEmpty()) {
                append(TITLE_ANCHOR_HEADER)
                append(boundedAnchor)
            }
        }
        val request = LlmRequest(
            messages = listOf(LlmMessage.system(system), LlmMessage.user(userContent)),
            maxTokens = output,
            temperature = 0.0,
            thinkingBudget = 0,
            responseFormat = TITLE_SCHEMA,
        )
        val reply = backend.complete(request)
        val parsed = if (reply.truncated) ParsedTitleReply(emptyList(), "") else parseTitleReply(reply.content)
        val refined = TitleRules.selectRefinedTitle(parsed.bestTitle, parsed.candidates, compiled.speakers) ?: instant
        return TitleResult(instant, refined, parsed.candidates)
    }

    private val LIST_ITEM = Regex("^\\s*(?:[-*•]|\\d+[.)])\\s+(.+?)\\s*$")

    /** Parses a refined-title reply into `(candidates, bestTitle)`, falling back to plain-text list items. */
    fun parseTitleReply(raw: String): ParsedTitleReply {
        val text = SummaryVerifier.stripReasoningAndFences(raw)
        val whole = parseValue(text)
        val parsed = when (whole) {
            is JSONObject -> replyFields(whole)
            is JSONArray -> ParsedTitleReply(whole.strings(), "")
            else -> null
        } ?: embeddedObjects(text).firstNotNullOfOrNull(::replyFields)
        return parsed ?: ParsedTitleReply(plainCandidates(text), "")
    }

    /** `{"candidates": [...]}` or a bare array; else the list items of a plain reply, ignoring introductory prose. */
    fun parseCandidates(raw: String): List<String> = parseTitleReply(raw).candidates

    private fun replyFields(obj: JSONObject): ParsedTitleReply? {
        val rawCands = obj.opt("candidates") as? JSONArray ?: obj.opt("title_candidates") as? JSONArray
        val rawBest = obj.opt("best_title") as? String
        return if (rawCands == null && rawBest == null) {
            null
        } else {
            ParsedTitleReply(rawCands.strings(), rawBest?.trim().orEmpty())
        }
    }

    private fun anchorLines(text: String): List<String> = TextRules.splitLines(text).mapNotNull { raw ->
        TextRules.collapse(TIMESTAMP_PREFIX.replace(raw, "")).takeIf(String::isNotEmpty)
    }

    private fun safeTailSubstring(text: String, span: Int): String {
        val rawStart = (text.length - span).coerceAtLeast(0)
        val start = if (
            rawStart > 0 &&
            Character.isLowSurrogate(text[rawStart]) &&
            Character.isHighSurrogate(text[rawStart - 1])
        ) {
            rawStart + 1
        } else {
            rawStart
        }
        return text.substring(start)
    }

    private fun clipAnchorLine(line: String, room: Int, keepEnd: Boolean): String {
        if (line.length <= room) return line
        val keep = room - 1
        return if (keepEnd) {
            val raw = safeTailSubstring(line, keep)
            val cut = raw.indexOf(' ')
            val part = if (cut in 0 until keep / 2) raw.substring(cut + 1) else raw
            "…$part"
        } else {
            val raw = line.substring(0, TextRules.safeCut(line, keep))
            val cut = raw.lastIndexOf(' ')
            val part = if (cut > keep / 2) raw.substring(0, cut) else raw
            "$part…"
        }
    }

    private fun takeAnchorLines(lines: List<String>, budget: Int, fromEnd: Boolean): List<String> {
        val picked = ArrayList<String>()
        var used = 0
        val ordered = if (fromEnd) lines.asReversed() else lines
        for (line in ordered) {
            val sep = if (picked.isNotEmpty()) 1 else 0
            if (used + sep + line.length <= budget) {
                picked += line
                used += sep + line.length
            } else {
                val room = budget - used - sep
                if (room >= TITLE_ANCHOR_MIN_CLIP) {
                    picked += clipAnchorLine(line, room, keepEnd = fromEnd)
                }
                break
            }
        }
        if (fromEnd) picked.reverse()
        return picked
    }

    /** List items of a plain reply, ignoring introductory prose; every non-empty line when there is no list. */
    private fun plainCandidates(text: String): List<String> {
        val listed = ArrayList<String>()
        val plain = ArrayList<String>()
        for (line in TextRules.splitLines(text)) {
            val stripped = line.trim()
            if (stripped.isEmpty() || stripped.startsWith("```")) continue
            val item = LIST_ITEM.find(line)?.groupValues?.get(1)?.trim()?.trim('"')?.trim('\'')
            val target = if (item != null) listed else plain
            val value = item ?: stripped.trim('"').trim('\'')
            if (value.isNotEmpty() && !value.startsWith("{") && !value.startsWith("}")) target += value
        }
        return listed.ifEmpty { plain }.take(MAX_FALLBACK_CANDIDATES)
    }

    /** The whole text as one JSON object or array, or null (a bare word is not a JSON reply). */
    private fun parseValue(text: String): Any? = runCatching {
        val tokener = JSONTokener(text)
        tokener.nextValue().takeIf { (it is JSONObject || it is JSONArray) && tokener.nextClean() == 0.toChar() }
    }.getOrNull()

    /**
     * fast_title `parse_reply`: the whole reply when it is a JSON object, else the last embedded object with a
     * `best_title` or `title_candidates` key (tolerating fences or chatter).
     */
    private fun parseReply(text: String): JSONObject? = when (val whole = parseValue(text)) {
        is JSONObject -> whole
        null -> embeddedObjects(text).lastOrNull { it.has("best_title") || it.has("title_candidates") }
        else -> null
    }

    /** Every JSON object that starts at a `{` of [text], in order. Title replies are short (<= 160 tokens). */
    private fun embeddedObjects(text: String): Sequence<JSONObject> =
        generateSequence(
            text.indexOf('{').takeIf { it >= 0 }
        ) { previous -> text.indexOf('{', previous + 1).takeIf { it >= 0 } }
            .mapNotNull { start ->
                runCatching {
                    JSONTokener(
                        text.substring(start)
                    ).nextValue()
                }.getOrNull() as? JSONObject
            }

    private fun JSONArray?.strings(): List<String> =
        if (this == null) {
            emptyList()
        } else {
            (0 until length()).mapNotNull {
                (
                    opt(
                        it
                    ) as? String
                    )?.trim()?.takeIf(String::isNotEmpty)
            }
        }

    private fun String.offsetByCodePointsOrEnd(count: Int): Int =
        if (codePointCount(0, length) <= count) length else offsetByCodePoints(0, count)
}
