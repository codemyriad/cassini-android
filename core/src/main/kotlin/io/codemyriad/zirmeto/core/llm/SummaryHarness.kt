package io.codemyriad.zirmeto.core.llm

/** A finished summary. [passes] is 1 on the happy path and 2 when the repair pass ran. */
data class SummaryResult(
    val summary: String,
    val verification: SummaryVerification,
    val repaired: Boolean,
    val passes: Int,
    val promptTokens: Int,
    val completionTokens: Int,
)

/** The end-to-end result: the prepared transcript, the verified summary and both title stages. */
data class PipelineResult(
    val compiled: CompiledTranscript,
    val summary: SummaryResult,
    val titles: TitleResult,
)

/**
 * The model-agnostic grounded single-pass summary with the zero-overhead verifier and conditional surgical repair
 * (`contract/LOCAL-LLM-TIERS.md` §2–3). Blocking: run it off the main thread, serialized with ASR and diarization.
 */
object SummaryHarness {
    const val REPAIR_REPEAT_PENALTY = 1.12

    /**
     * One `strict-v3` pass at temperature 0 with no repeat penalty. A verified draft returns at once (zero extra
     * calls); otherwise exactly one bounded repair pass names the failures, with `repeat_penalty` 1.12 only for a
     * repetition loop. The repaired output wins when it passes or has strictly fewer problems.
     *
     * [thinkingBudget] is the tier's reasoning budget; the backend's effective budget is added to [maxTokens] so a
     * thinking model never spends the visible answer's tokens on reasoning, and the transcript is recompressed when
     * that larger reservation no longer fits [ctxSize].
     */
    fun summarize(
        backend: LlmBackend,
        compiled: CompiledTranscript,
        ctxSize: Int,
        maxTokens: Int = SummaryPrompt.DEFAULT_MAX_TOKENS,
        thinkingBudget: Int = 0,
    ): SummaryResult {
        val counter = TokenCounter.of(backend)
        val maxOutput = maxTokens + backend.effectiveThinkingBudget(thinkingBudget).coerceAtLeast(0)
        val fitted = refit(compiled, ctxSize, maxOutput, counter)
        val first = backend.complete(LlmRequest(SummaryPrompt.messages(fitted), maxOutput, 0.0, thinkingBudget))
        val draft = SummaryVerifier.sanitize(first.content)
        val verification = SummaryVerifier.verify(draft, first.finishReason)
        if (verification.ok) {
            return SummaryResult(draft, verification, false, 1, first.promptTokens, first.completionTokens)
        }
        val repairRequest = LlmRequest(
            messages = SummaryPrompt.repairMessages(fitted, draft, verification, ctxSize, maxOutput, counter),
            maxTokens = maxOutput,
            temperature = 0.0,
            thinkingBudget = thinkingBudget,
            repeatPenalty = if (verification.degenerateLoop != null) REPAIR_REPEAT_PENALTY else null,
        )
        val second = backend.complete(repairRequest)
        val repaired = SummaryVerifier.sanitize(second.content)
        val repairedVerification = SummaryVerifier.verify(repaired, second.finishReason)
        val useRepair = repairedVerification.ok || repairedVerification.reasons.size < verification.reasons.size
        return SummaryResult(
            summary = if (useRepair) repaired else draft,
            verification = if (useRepair) repairedVerification else verification,
            repaired = useRepair,
            passes = 2,
            promptTokens = first.promptTokens + second.promptTokens,
            completionTokens = first.completionTokens + second.completionTokens,
        )
    }

    /**
     * The whole pipeline for one transcript on a selected tier ([launch]): compile (pass-through or deterministic
     * compression), the optional Stage 1 instant title delivered to [onInstantTitle] before the summary starts, the
     * grounded summary, then the Stage 2 refined title. A Stage 1 budget failure never blocks the summary.
     */
    fun run(
        backend: LlmBackend,
        transcript: String,
        launch: LlamaLaunch,
        maxTokens: Int = SummaryPrompt.DEFAULT_MAX_TOKENS,
        onInstantTitle: ((String) -> Unit)? = null,
    ): PipelineResult {
        val counter = TokenCounter.of(backend)
        val maxOutput = maxTokens + backend.effectiveThinkingBudget(launch.thinkingBudget).coerceAtLeast(0)
        val compiled = SummaryPrompt.compile(transcript, launch.ctxSize, maxOutput, counter)
        val instant = onInstantTitle?.let { deliver ->
            // A sketch that cannot fit is only a missing draft title; runtime failures still propagate.
            val title = try {
                MeetingTitles.instant(backend, compiled, launch.ctxSize)
            } catch (@Suppress("SwallowedException") error: ContextBudgetException) {
                null
            } catch (@Suppress("SwallowedException") error: BudgetExceededException) {
                null
            }
            title?.also(deliver)
        }
        val summary = summarize(backend, compiled, launch.ctxSize, maxTokens, launch.thinkingBudget)
        val titles = MeetingTitles.refine(backend, compiled, summary.summary, launch.ctxSize, instant)
        return PipelineResult(compiled, summary, titles)
    }

    /** Revalidates [compiled] against the effective output reservation; compresses only when it would overflow. */
    private fun refit(
        compiled: CompiledTranscript,
        ctxSize: Int,
        maxOutput: Int,
        counter: TokenCounter
    ): CompiledTranscript {
        val overhead = SummaryPrompt.overheadTokens(compiled.speakers, compiled.languageName, counter)
        val budget = ctxSize - maxOutput - overhead
        if (budget <= 0) {
            throw ContextBudgetException(
                "Insufficient context budget: ctx_size=$ctxSize cannot fit effective_max_tokens=$maxOutput " +
                    "+ prompt_overhead_tokens=$overhead",
            )
        }
        if (counter.count(compiled.text) <= budget) return compiled
        val text = TranscriptCompressor.fit(compiled.text, budget, counter, compiled.language)
        return compiled.copy(text = text, estimatedTokens = counter.count(text), compressed = true)
    }
}
