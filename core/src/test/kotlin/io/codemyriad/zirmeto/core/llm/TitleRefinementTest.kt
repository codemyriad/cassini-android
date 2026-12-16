package io.codemyriad.zirmeto.core.llm

import io.codemyriad.zirmeto.core.models.ModelCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory
import java.text.Normalizer
import java.text.Normalizer.Form.NFD

/** D-1535: the standalone title request of the small optional model, and what it may publish. */
class TitleRefinementTest {
    private val requests = mutableListOf<LlmRequest>()
    private val meeting = """
        Anna: We need to plan the Orion billing migration before the audit.
        Bob: The Stripe webhook retries are the main risk. We have 14 failing invoices.
        Anna: Then Bob migrates the invoices first.
    """.trimIndent()

    private fun backend(reply: String, finish: String = "stop") = object : LlmBackend {
        override fun complete(request: LlmRequest) = LlmCompletion(reply, finish).also { requests += request }
    }

    private fun refine(vararg candidates: String, best: String = candidates.first(), text: String = meeting): String? {
        val titles = candidates.joinToString { "\"$it\"" }
        val reply = """{"candidates": [$titles], "best_title": "$best"}"""
        return TitleRefinement.refine(backend(reply), text, TitleRefinement.TIER.model.ctxSize)
    }

    @Test fun oneRequestWithThinkingOffAndNoProjector() {
        assertEquals("Orion billing migration", refine("Orion billing migration"))
        val request = requests.single()
        assertEquals(0, request.thinkingBudget)
        val body = request.toChatCompletionJson("model")
        assertFalse(body.getJSONObject("chat_template_kwargs").getBoolean("enable_thinking"))
        assertEquals(0, body.getInt("reasoning_budget_tokens"))
        assertTrue(body.getJSONObject("response_format").getJSONObject("json_schema").has("schema"))
        val model = TitleRefinement.TIER.model
        val launch = TierSelection.Local(TitleRefinement.TIER, model.id, model.kvCache, gpuBacked = false).launch()
        assertEquals(0, launch.thinkingBudget)
        assertEquals("0", launch.serverArgs().last())
        assertFalse(launch.serverArgs().any { "mmproj" in it })
        assertEquals(listOf("qwen3.5-0.8b-q4_k_m.gguf"), ModelCatalog.TITLE_REFINEMENT.artifacts.map { it.name })
    }

    @Test fun theSharedCatalogNeverSelectsTheTitleModelForSummaries() {
        assertTrue(LocalLlmTiers.bundled().tiers.none { it.model.id == ModelCatalog.TITLE_REFINEMENT.id })
    }

    @Test fun inventedNamesAndNumbersFallBackToAGroundedCandidate() {
        assertEquals("Stripe webhook retries", refine("Apollo billing migration", "Stripe webhook retries"))
        assertEquals("Stripe webhook retries", refine("Orion migration for 15 invoices", "Stripe webhook retries"))
        assertEquals("Orion migration for 14 invoices", refine("Orion migration for 14 invoices"))
        assertNull(refine("Apollo launch plan", "Kubernetes upgrade"))
    }

    @Test fun inflectionsOfSpokenWordsAreGrounded() {
        assertEquals("Migrating Stripe invoice", refine("Migrating Stripe invoice"))
        assertNull(refine("Orientation billboard"))
    }

    @Test fun genericTruncatedAndEmptyRepliesKeepTheCurrentTitle() {
        assertNull(refine("Weekly Sync", "Team Meeting"))
        assertNull(TitleRefinement.refine(backend("""{"best_title": "Orion bill""", "length"), meeting, 4096))
        assertNull(TitleRefinement.refine(backend(""), meeting, 4096))
    }

    @Test fun cjkTitlesNeedTheirCharactersInTheTranscript() {
        val text = "Speaker 1: 今日は新しい予約システムの導入について話します。"
        assertEquals("新しい予約システムの導入", refine("新しい予約システムの導入", text = text))
        assertNull(refine("採用面接の進め方と評価", text = text))
    }

    @Test fun japaneseVoicedKanaStayIntact() {
        val text = "Speaker 1: 今日はバグ修正とデザインレビューの予定、プロジェクトの進捗を話します。"
        val titles = listOf("バグ修正", "デザインレビュー", "プロジェクトの進捗")
        for (title in titles) {
            assertEquals(title, refine(title, text = text))
            assertEquals("decomposed transcript", title, refine(title, text = Normalizer.normalize(text, NFD)))
            assertEquals("decomposed title", title, refine(Normalizer.normalize(title, NFD), text = text))
        }
        assertEquals("half-width transcript", "バグ修正", refine("バグ修正", text = "Speaker 1: ﾊﾞｸﾞ修正を始めます。"))
        // Voicing tells words apart: "ハク" is not "バグ".
        assertNull(refine("ハククラス", text = "Speaker 1: バググラス"))
    }

    @Test fun koreanHangulStaysIntact() {
        val text = "Speaker 1: 오늘은 결제 시스템 이전과 버그 수정 일정을 이야기합니다."
        for (title in listOf("결제 시스템 이전", "버그 수정 일정")) {
            assertEquals(title, refine(title, text = text))
            assertEquals("decomposed transcript", title, refine(title, text = Normalizer.normalize(text, NFD)))
        }
        assertNull(refine("채용 면접 평가", text = text))
    }

    @Test fun foldingStripsAccentsButNotKanaVoicingOrHangul() {
        assertEquals("perche resume", TitleRules.fold("Perché Résumé"))
        assertEquals("バグ ぱ", TitleRules.fold("ﾊﾞｸﾞ は\u309a"))
        assertEquals("회의", TitleRules.fold(Normalizer.normalize("회의", NFD)))
    }

    @Test fun longTranscriptStaysNearLinear() {
        fun cpu(turns: Int): Long {
            val lines = List(turns) { "Speaker ${it % 3 + 1}: item$it needs review before the Orion release" }
            val text = lines.joinToString("\n")
            val bean = ManagementFactory.getThreadMXBean()
            val before = bean.currentThreadCpuTime
            assertEquals("Orion release", refine("Orion release", text = text))
            return bean.currentThreadCpuTime - before
        }
        cpu(WARM_UP)
        val half = cpu(TURNS / 2)
        // Linear work doubles. Pairwise work would quadruple and, at this size, take minutes.
        assertTrue(cpu(TURNS) < maxOf(half * 3, FLOOR_NANOS))
    }

    private companion object {
        const val WARM_UP = 2_000
        const val TURNS = 12_500
        const val FLOOR_NANOS = 3_000_000_000L
    }
}
