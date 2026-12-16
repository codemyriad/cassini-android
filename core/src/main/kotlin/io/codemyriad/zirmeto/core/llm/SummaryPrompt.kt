package io.codemyriad.zirmeto.core.llm

/**
 * A transcript prepared for the summary prompt: [text] is the full transcript whenever it fits the safe budget
 * ([compressed] false), [speakers] the roster in order of first appearance, [language] a detected code or `unknown`.
 */
data class CompiledTranscript(
    val text: String,
    val speakers: List<String>,
    val language: String,
    val languageName: String,
    val estimatedTokens: Int,
    val compressed: Boolean,
    val originalEstimatedTokens: Int,
)

/** The context of a request does not fit even the fixed prompt and output reservation. */
class ContextBudgetException(message: String) : IllegalArgumentException(message)

/**
 * The `strict-v3` grounded summary prompt (`greedy-grounded`, `cassini-summary-llm` #34): the visual 7-heading
 * `Template:` block, the exact transcript speaker roster, the chronological reversal and cancellation rule and the
 * explicit-only Action Items rule. Sent with temperature 0 and no repeat penalty.
 */
object SummaryPrompt {
    /** The 7 headings, verbatim and in this order (`contract/LOCAL-LLM-TIERS.md`). */
    val REQUIRED_HEADINGS = listOf(
        "# Meeting Summary",
        "## Overview",
        "## Key Points",
        "## Decisions",
        "## Action Items",
        "## Open Questions",
        "## Next Step",
    )

    const val UNKNOWN_LANGUAGE = "unknown"
    const val UNKNOWN_LANGUAGE_NAME = "the same language as the transcript"
    const val TRANSCRIPT_PREFIX = "Transcript:\n\n"

    /** Chat-template framing margin added to every measured prompt. */
    const val FRAMING_TOKENS = 128

    const val DEFAULT_MAX_TOKENS = 1600

    val TEMPLATE = """
        Template:

        # Meeting Summary

        ## Overview

        One short paragraph covering the purpose of the meeting, the main outcome, and the current status.

        ## Key Points

        - Point 1
        - Point 2
        - Point 3

        ## Decisions

        - Decision 1
        - Decision 2

        ## Action Items

        - [ ] Owner - action item, due date if known
        - [ ] Owner - action item, due date if known

        ## Open Questions

        - Question 1
        - Question 2

        ## Next Step

        One short paragraph describing the most likely immediate follow-up.
    """.trimIndent()

    fun systemPrompt(speakers: List<String>, languageName: String): String {
        val roster = if (speakers.isNotEmpty()) {
            "Known speakers (use these exact labels when attributing commitments): ${speakers.joinToString(", ")}."
        } else {
            "Use only speaker labels present in the transcript, or 'Unassigned' if unclear."
        }
        return "You are a precise meeting-summary editor. Given a meeting transcript, write a faithful, " +
            "concise Markdown summary that follows the template below verbatim.\n\n" +
            "Rules:\n" +
            "- Preserve EVERY heading verbatim and in the exact order shown.\n" +
            "- Write all body text in the primary language of the transcript " +
            "($languageName), while keeping the 7 English headings verbatim.\n" +
            "- Grounding (CRITICAL): state ONLY facts, numbers, dates, decisions, and names explicitly " +
            "present in the transcript. Never invent, extrapolate, or assume unstated details.\n" +
            "- Speakers: $roster\n" +
            "- Decisions & Reversals: list concrete agreements and choices. If an earlier proposal is " +
            "later cancelled, postponed, or reversed, record ONLY the final outcome (briefly noting " +
            "the change) — never list cancelled plans as active decisions or tasks.\n" +
            "- Action Items: list ONLY concrete tasks that a speaker explicitly agreed to do or was " +
            "explicitly asked and accepted to do (`- [ ] Owner - action item, due date if stated`). " +
            "If no concrete tasks were explicitly committed, write `None.` — NEVER infer or invent " +
            "tasks from general discussion.\n" +
            "- Coverage: read through the entire transcript including the wrap-up so late decisions " +
            "and commitments are not missed.\n" +
            "- If a section has no grounded content, write `None.` on a single line under its heading. " +
            "Never omit a heading.\n" +
            "- Output ONLY the filled Markdown starting with `# Meeting Summary`. No preamble, no " +
            "commentary, no code fences.\n\n" +
            TEMPLATE
    }

    fun messages(compiled: CompiledTranscript): List<LlmMessage> = listOf(
        LlmMessage.system(systemPrompt(compiled.speakers, compiled.languageName)),
        LlmMessage.user(TRANSCRIPT_PREFIX + compiled.text),
    )

    /** Tokens of everything but the transcript: system prompt with roster, user prefix and framing. */
    fun overheadTokens(speakers: List<String>, languageName: String, counter: TokenCounter): Int =
        counter.count(systemPrompt(speakers, languageName)) + counter.count(TRANSCRIPT_PREFIX) + FRAMING_TOKENS

    /**
     * Passes the trimmed transcript untouched when it fits `ctxSize - maxOutputTokens - overhead`, measured with the
     * actual roster; compresses deterministically only when it would overflow. [maxOutputTokens] must already include
     * any reasoning budget ([LlamaLaunch.effectiveMaxTokens]).
     */
    fun compile(
        transcript: String,
        ctxSize: Int,
        maxOutputTokens: Int = DEFAULT_MAX_TOKENS,
        counter: TokenCounter = TokenCounter.ESTIMATE,
    ): CompiledTranscript {
        val cleaned = transcript.trim()
        val speakers = TranscriptText.speakers(cleaned)
        val language = TranscriptText.detectLanguage(cleaned) ?: UNKNOWN_LANGUAGE
        val languageName = TranscriptText.languageName(language) ?: UNKNOWN_LANGUAGE_NAME
        val original = counter.count(cleaned)
        val overhead = overheadTokens(speakers, languageName, counter)
        val budget = ctxSize - maxOutputTokens - overhead
        if (budget <= 0) {
            throw ContextBudgetException(
                "Insufficient context budget: ctx_size=$ctxSize cannot fit max_output_tokens=$maxOutputTokens " +
                    "+ prompt_overhead_tokens=$overhead",
            )
        }
        if (original <= budget) {
            return CompiledTranscript(cleaned, speakers, language, languageName, original, false, original)
        }
        val fitted = TranscriptCompressor.fit(cleaned, budget, counter, language)
        return CompiledTranscript(fitted, speakers, language, languageName, counter.count(fitted), true, original)
    }

    /** Draft bound of the repair prompt: the source transcript always has priority over the failed draft. */
    private const val REPAIR_DRAFT_TOKENS = 1500
    private const val REPAIR_MIN_DRAFT_TOKENS = 64
    private const val REPAIR_FRAMING_TOKENS = 300

    /**
     * The single bounded repair prompt, stating the exact verifier failures. It strictly fits [ctxSize]: the failed
     * draft shrinks or goes before any source evidence is compressed.
     */
    @Suppress("LongParameterList") // the reference build_repair_messages inputs, each needed to fit ctxSize exactly
    fun repairMessages(
        compiled: CompiledTranscript,
        draft: String,
        verification: SummaryVerification,
        ctxSize: Int,
        maxOutputTokens: Int,
        counter: TokenCounter,
    ): List<LlmMessage> {
        val issues = verification.reasons.joinToString("; ")
        val system = "You are repairing a meeting summary that failed structural validation. " +
            "Output ONLY the corrected Markdown following all 7 verbatim headings in exact order: " +
            REQUIRED_HEADINGS.joinToString(", ") +
            ". Stay strictly grounded in the transcript, eliminate any repetition loops, " +
            "and write the body in ${compiled.languageName}. Do not invent details."
        val fixed = counter.count(system) + counter.count(issues) + REPAIR_FRAMING_TOKENS
        val available = ctxSize - maxOutputTokens - fixed
        if (available <= 0) {
            throw ContextBudgetException(
                "Insufficient context budget for repair: ctx_size=$ctxSize, max_output_tokens=$maxOutputTokens, " +
                    "fixed_tokens=$fixed",
            )
        }
        val source = TranscriptCompressor.fit(compiled.text, available, counter, compiled.language)
        val remaining = available - counter.count(source)
        val draftBudget = if (remaining >= REPAIR_MIN_DRAFT_TOKENS) minOf(REPAIR_DRAFT_TOKENS, remaining) else 0
        val bounded = if (draftBudget > 0) TranscriptCompressor.trimToBudget(draft.trim(), draftBudget, counter) else ""
        val user = if (bounded.isNotEmpty()) {
            "Validation issues to fix: $issues\n\nPrevious draft:\n$bounded\n\nSource transcript:\n$source"
        } else {
            "Validation issues to fix: $issues\n\nSource transcript:\n$source"
        }
        return listOf(LlmMessage.system(system), LlmMessage.user(user))
    }
}
