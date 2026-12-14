package io.codemyriad.cassini.core.llm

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

/**
 * 2-stage progressive titles (`contract/LOCAL-LLM-TIERS.md` §4). Stage 1 ([instant]) names the meeting from the
 * opening sketch before the summary finishes, so the UI never shows a generic placeholder; it is optional and its
 * failure never blocks the summary. Stage 2 ([refine]) asks for 3 JSON candidates from the verified summary and picks
 * the most specific one that passes the script-aware anti-generic validation, in the transcript's language.
 */
@Suppress("TooManyFunctions") // both title stages and their reply parsing, kept together for parity review
object MeetingTitles {
    private const val INSTANT_MAX_TOKENS = 96
    private const val REFINED_MAX_TOKENS = 160
    private const val SUMMARY_CHARS = 4500
    private const val MAX_FALLBACK_CANDIDATES = 5
    private const val CANDIDATES = 3
    private val NOT_PLAIN_TITLE = listOf("{", "[", "```")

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

    /** The Stage 2 `response_format`: exactly 3 string candidates. */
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
                            JSONObject().put(
                                "candidates",
                                JSONObject().put("type", "array").put("items", JSONObject().put("type", "string"))
                                    .put("minItems", CANDIDATES).put("maxItems", CANDIDATES),
                            ),
                        )
                        .put("required", JSONArray().put("candidates"))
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
        "You write concise, specific meeting titles. Return JSON matching " +
            "{\"candidates\": [\"...\", \"...\", \"...\"]} with 3 distinct candidate titles " +
            "in $languageName. Each title must be 3-9 words (or <= 24 chars " +
            "for CJK), name the concrete topic/project/decision, and avoid generic fillers " +
            "like 'Meeting Summary', 'Weekly Sync', 'Team Discussion', or 'Update'."

    /**
     * Stage 1: one short request at temperature 0 with reasoning off. Null when the reply was truncated, empty or held
     * no acceptable title; raw JSON is never promoted to a title.
     */
    fun instant(backend: LlmBackend, compiled: CompiledTranscript, ctxSize: Int): String? {
        val counter = TokenCounter.of(backend)
        val output = INSTANT_MAX_TOKENS + backend.effectiveThinkingBudget(0).coerceAtLeast(0)
        val fixed = instantMessages("", compiled.language).sumOf { counter.count(it.content) } + SummaryPrompt.FRAMING_TOKENS
        val available = ctxSize - output - fixed
        if (available <= 0) {
            throw ContextBudgetException(
                "Insufficient context budget for instant title: ctx_size=$ctxSize, output=$output, fixed=$fixed"
            )
        }
        val sketch = TranscriptCompressor.trimToBudget(TitleSketch.build(compiled.text), available, counter)
        val reply = backend.complete(LlmRequest(instantMessages(sketch, compiled.language), output, 0.0, 0))
        return if (reply.truncated) null else instantTitle(reply.content, compiled.speakers)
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
     * Stage 2: 3 candidates from the verified [summary] (JSON schema, with a plain-text list fallback), ranked by
     * specificity. Falls back to [instant] when no candidate is acceptable or the reply was truncated.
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
        val fixed = counter.count(system) + counter.count(prefix) + SummaryPrompt.FRAMING_TOKENS
        val available = ctxSize - output - fixed
        if (available <= 0) {
            throw ContextBudgetException(
                "Insufficient context budget for refined title: ctx_size=$ctxSize, output=$output, fixed=$fixed"
            )
        }
        val head = summary.substring(0, TextRules.safeCut(summary, summary.offsetByCodePointsOrEnd(SUMMARY_CHARS)))
        val bounded = TranscriptCompressor.trimToBudget(head, available, counter)
        val request = LlmRequest(
            messages = listOf(LlmMessage.system(system), LlmMessage.user(prefix + bounded)),
            maxTokens = output,
            temperature = 0.0,
            thinkingBudget = 0,
            responseFormat = TITLE_SCHEMA,
        )
        val reply = backend.complete(request)
        val candidates = if (reply.truncated) emptyList() else parseCandidates(reply.content)
        val refined = TitleRules.pickBest(candidates, compiled.speakers) ?: instant
        return TitleResult(instant, refined, candidates)
    }

    private val LIST_ITEM = Regex("^\\s*(?:[-*•]|\\d+[.)])\\s+(.+?)\\s*$")

    /** `{"candidates": [...]}` or a bare array; else the list items of a plain reply, ignoring introductory prose. */
    fun parseCandidates(raw: String): List<String> {
        val text = SummaryVerifier.stripReasoningAndFences(raw)
        val whole = parseValue(text)
        val json = whole as? JSONArray
            ?: (whole as? JSONObject)?.optJSONArray("candidates")
            ?: embeddedObjects(text).firstNotNullOfOrNull { it.optJSONArray("candidates") }
        return json?.strings() ?: plainCandidates(text)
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
