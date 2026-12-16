package io.codemyriad.zirmeto.summary

import io.codemyriad.zirmeto.core.llm.BudgetExceededException
import io.codemyriad.zirmeto.core.llm.ContextBudgetException
import io.codemyriad.zirmeto.core.llm.LlmBackend
import io.codemyriad.zirmeto.core.llm.MeetingTitles
import io.codemyriad.zirmeto.core.llm.SummaryHarness
import io.codemyriad.zirmeto.core.llm.SummaryPrompt
import io.codemyriad.zirmeto.core.llm.TierSelection
import io.codemyriad.zirmeto.core.llm.TitleRefinement
import io.codemyriad.zirmeto.core.llm.TokenCounter
import io.codemyriad.zirmeto.data.db.NoteSummary
import io.codemyriad.zirmeto.data.db.SummaryDao
import io.codemyriad.zirmeto.data.db.SummaryInput
import io.codemyriad.zirmeto.data.db.SummaryMatch
import kotlinx.coroutines.CancellationException

/** The blocking worker owns no Room transaction while it is in the model. */
internal class SummaryPipeline(
    private val dao: SummaryDao,
    private val label: (Int) -> String,
    private val clock: () -> Long,
    private val checkpoint: () -> Unit,
) {
    fun prepare(id: String, titleOnly: Boolean = false): SummaryInput? =
        dao.input(id, label)?.takeUnless { titleOnly && it.userTitle }

    fun refineDraft(id: String, input: SummaryInput, tier: TierSelection.Local, backend: LlmBackend) {
        if (input.userTitle) return
        val title = try {
            TitleRefinement.refine(backend, input.text, tier.ctxSize)
        } catch (_: ContextBudgetException) {
            null
        } ?: return
        checkpoint()
        dao.publish(NoteSummary(id, digest = input.digest), title, label, clock())
    }

    fun run(id: String, input: SummaryInput, tier: TierSelection.Local, weights: String, backend: LlmBackend) {
        val record = NoteSummary(
            id,
            digest = input.digest,
            model = tier.modelId,
            weights = weights,
            prompt = "strict-v3",
        )
        val compiled = SummaryPrompt.compile(input.text, tier.ctxSize, counter = TokenCounter.of(backend))
        checkpoint()
        val instant = try {
            if (input.userTitle) null else MeetingTitles.instant(backend, compiled, tier.ctxSize)
        } catch (_: BudgetExceededException) {
            null
        } catch (_: ContextBudgetException) {
            null
        }
        checkpoint()
        if (instant != null && dao.publish(record, instant, label, clock()) == SummaryMatch.GONE) return
        val summary = SummaryHarness.summarize(backend, compiled, tier.ctxSize, thinkingBudget = tier.thinkingBudget)
        checkpoint()
        check(summary.verification.ok)
        val verified = record.copy(body = summary.summary)
        val match = dao.publish(verified, null, label, clock())
        if (match != SummaryMatch.CURRENT || input.userTitle || dao.saved(id)?.titleSource == "user") return
        // Refinement is optional once the verified body is durable.
        val title = try {
            MeetingTitles.refine(backend, compiled, summary.summary, tier.ctxSize, instant).refined
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
            null
        } catch (_: LinkageError) {
            null
        }
        checkpoint()
        if (title != null && title != instant) dao.publish(record, title, label, clock())
    }
}
