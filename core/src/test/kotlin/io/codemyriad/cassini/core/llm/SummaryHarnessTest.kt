package io.codemyriad.cassini.core.llm

import io.codemyriad.cassini.core.llm.HarnessParity.objects
import io.codemyriad.cassini.core.llm.HarnessParity.sha256
import io.codemyriad.cassini.core.llm.HarnessParity.stringOrNull
import io.codemyriad.cassini.core.llm.HarnessParity.strings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory

/** The `strict-v3` prompt, transcript compilation, the 7-heading verifier and the single-pass repair guard. */
class SummaryHarnessTest {
    private val parity = HarnessParity.json
    private val speakers = listOf("Anna", "Bob O'Neil", "Chiara")
    private val verified = parity.getJSONObject("verify").getJSONObject("ok").getString("summary")

    @Test fun strictV3PromptIsTheReferencePromptByteForByte() {
        val prompts = parity.getJSONObject("prompts")
        assertEquals(
            prompts.getString("summary_roster_sha256"),
            sha256(SummaryPrompt.systemPrompt(speakers, "Italian"))
        )
        assertEquals(
            prompts.getString("summary_no_roster_sha256"),
            sha256(SummaryPrompt.systemPrompt(emptyList(), SummaryPrompt.UNKNOWN_LANGUAGE_NAME)),
        )
        val prompt = SummaryPrompt.systemPrompt(speakers, "Italian")
        assertTrue(
            prompt.contains(
                "Known speakers (use these exact labels when attributing commitments): Anna, Bob O'Neil, Chiara."
            )
        )
        assertTrue(prompt.contains("record ONLY the final outcome"))
        assertTrue(prompt.contains("NEVER infer or invent tasks from general discussion"))
        assertTrue(prompt.endsWith(SummaryPrompt.TEMPLATE))
        SummaryPrompt.REQUIRED_HEADINGS.forEach { assertTrue(it, SummaryPrompt.TEMPLATE.contains("\n$it\n")) }
    }

    @Test fun rosterAndLanguageMatchTheReference() {
        val roster = parity.getJSONObject("speakers")
        assertEquals(roster.getJSONArray("expected").strings(), TranscriptText.speakers(roster.getString("transcript")))
        val language = parity.getJSONObject("language")
        assertEquals(language.getString("en"), TranscriptText.detectLanguage(roster.getString("transcript")))
        assertEquals(language.getString("it"), TranscriptText.detectLanguage(language.getString("it_text")))
        assertNull(TranscriptText.detectLanguage("hello world"))
        assertEquals("Italian", TranscriptText.languageName("it"))
        assertEquals("Portuguese", TranscriptText.languageName("pt-BR"))
        assertEquals("Italian", TranscriptText.languageName("italian"))
        assertNull(TranscriptText.languageName("unknown"))
        assertEquals(
            listOf("Zoë", "Ngô Bảo", "D'Arcy"),
            TranscriptText.speakers("Zoë: ciao a tutti\nNgô Bảo: xin chào\n[00:01] D'Arcy: hi\nzoë: again")
        )
    }

    @Test fun verifierMatchesTheReference() {
        val cases = parity.getJSONObject("verify")
        for (name in cases.keys()) {
            val case = cases.getJSONObject(name)
            val verification = SummaryVerifier.verify(case.getString("summary"), case.getString("finish"))
            assertEquals(name, case.getJSONArray("reasons").strings(), verification.reasons)
        }
        val loops = parity.getJSONObject("loops")
        for (name in loops.keys()) {
            assertEquals(
                name,
                loops.stringOrNull(name),
                SummaryVerifier.repetitionLoop(cases.getJSONObject(name).getString("summary"))
            )
        }
        assertTrue(SummaryVerifier.verify(cases.getJSONObject("placeholders").getString("summary")).placeholdersEchoed)
    }

    @Test fun loopGuardIgnoresBlankLinesHeadingsAndNoneMarkers() {
        // Headings repeat only as headings (the verifier reports duplicates); interleaved items keep word spans distinct.
        val headings = List(4) { "### Notes for the audit trail section\n- item $it" }.joinToString("\n")
        val repeated = verified + "\n" + List(5) { "None." }.joinToString("\n\n") + "\n" + headings
        assertNull(SummaryVerifier.repetitionLoop(repeated))
        val deadline = "- [ ] Bob O'Neil - fix the VAT footer, Friday"
        val distinct = verified.replace(
            deadline,
            "$deadline\n- [ ] Anna - update the audit plan, Friday\n- [ ] Chiara - email Nordic customers, Friday"
        )
        assertTrue(SummaryVerifier.verify(distinct).ok)
    }

    @Test fun sanitizerMatchesTheReference() {
        for (case in parity.getJSONArray("sanitize").objects()) {
            assertEquals(
                case.getString("raw"),
                case.getString("clean"),
                SummaryVerifier.sanitize(case.getString("raw"))
            )
        }
    }

    @Test fun happyPathIsOneGreedyPassWithNoRepeatPenalty() {
        val backend = FakeBackend(
            LlmCompletion("<think>plan</think>\n$verified", promptTokens = 900, completionTokens = 200)
        )
        val compiled = SummaryPrompt.compile(transcript(), ctxSize = 16384)
        val result = SummaryHarness.summarize(backend, compiled, ctxSize = 16384)
        assertEquals(1, result.passes)
        assertFalse(result.repaired)
        assertEquals(verified, result.summary)
        val request = backend.requests.single()
        assertEquals(0.0, request.temperature, 0.0)
        assertNull(request.repeatPenalty)
        assertEquals(0, request.thinkingBudget)
        assertEquals(SummaryPrompt.DEFAULT_MAX_TOKENS, request.maxTokens)
        assertEquals(SummaryPrompt.systemPrompt(speakers, "English"), request.messages[0].content)
        assertEquals(SummaryPrompt.TRANSCRIPT_PREFIX + transcript().trim(), request.messages[1].content)
    }

    @Test fun repairRunsOnceWithTheFailuresAndRepeatPenaltyOnlyForLoops() {
        val looping = verified + "\n" + List(4) { "- The retry dashboard needs an owner today." }.joinToString("\n")
        val backend = FakeBackend(LlmCompletion(looping), LlmCompletion(verified))
        val compiled = SummaryPrompt.compile(transcript(), ctxSize = 16384)
        val result = SummaryHarness.summarize(backend, compiled, ctxSize = 16384)
        assertEquals(2, result.passes)
        assertTrue(result.repaired)
        assertEquals(verified, result.summary)
        val repair = backend.requests[1]
        assertEquals(SummaryHarness.REPAIR_REPEAT_PENALTY, checkNotNull(repair.repeatPenalty), 0.0)
        assertTrue(repair.messages[1].content.startsWith("Validation issues to fix: degenerate loop: repeated line 4x"))
        assertTrue(repair.messages[1].content.contains("Source transcript:\n"))

        val missing = verified.replace("## Open Questions\n\nNone.\n\n", "")
        val stubborn = FakeBackend(LlmCompletion(missing), LlmCompletion("garbage"))
        val kept = SummaryHarness.summarize(stubborn, compiled, ctxSize = 16384)
        assertNull("no repeat penalty without a loop", stubborn.requests[1].repeatPenalty)
        assertFalse("a worse repair never replaces the draft", kept.repaired)
        assertEquals(missing, kept.summary)
        assertEquals(2, stubborn.requests.size)
    }

    @Test fun truncatedOrEchoedTemplateTriggersRepair() {
        val template = SummaryPrompt.TEMPLATE.removePrefix("Template:\n\n")
        for (first in listOf(LlmCompletion(template), LlmCompletion(verified, LlmCompletion.FINISH_LENGTH))) {
            val backend = FakeBackend(first, LlmCompletion(verified))
            val result = SummaryHarness.summarize(backend, SummaryPrompt.compile(transcript(), 16384), 16384)
            assertTrue(result.verification.ok)
            assertEquals(2, backend.requests.size)
        }
    }

    /** D-1473: one echoed template line is enough to fail; grounded lines that merely start alike pass. */
    @Test fun anySingleEchoedPlaceholderLineFailsVerification() {
        val echoes = listOf(
            "- Point 1",
            "- Decision 12",
            "  - question 3  ",
            "- [ ] Owner - action item, due date if known",
            "One short paragraph covering the purpose of the meeting, the main outcome, and the current status.",
            "One short paragraph describing the most likely immediate follow-up.",
        )
        for (echo in echoes) {
            val risk = "- Webhook retries are the main risk."
            val summary = verified.replace(risk, "$risk\n$echo")
            val verification = SummaryVerifier.verify(summary)
            assertTrue(echo, verification.placeholdersEchoed)
            assertEquals(echo, listOf("template placeholders echoed"), verification.reasons)
        }
        for (grounded in listOf(
            "- Point 1 of the contract was renegotiated",
            "- Decision 2026 budget approved by Anna",
            "- [ ] Bob O'Neil - action item from the audit, Friday",
            "- Points 1 to 3 were deferred",
        )) {
            val summary = verified.replace("- Webhook retries are the main risk.", grounded)
            assertTrue(grounded, SummaryVerifier.verify(summary).ok)
        }
    }

    /** The repair pass is bounded: a repair that still echoes the template keeps the draft and reports the failure. */
    @Test fun stubbornPlaceholderEchoIsReportedNotAccepted() {
        val template = SummaryPrompt.TEMPLATE.removePrefix("Template:\n\n")
        val backend = FakeBackend(LlmCompletion(template), LlmCompletion(template))
        val result = SummaryHarness.summarize(backend, SummaryPrompt.compile(transcript(), 16384), 16384)
        assertEquals(2, backend.requests.size)
        assertFalse(result.repaired)
        assertFalse(result.verification.ok)
        assertTrue(result.verification.placeholdersEchoed)
        assertTrue(
            "the repair names the echo",
            backend.requests[1].messages.any { it.content.contains("template placeholders echoed") },
        )
    }

    @Test fun thinkingBudgetIsReservedOnTopOfTheAnswer() {
        val backend = FakeBackend(LlmCompletion(verified))
        SummaryHarness.summarize(
            backend,
            SummaryPrompt.compile(transcript(), 24576, 1600 + 1024),
            24576,
            thinkingBudget = 1024
        )
        assertEquals(1600 + 1024, backend.requests.single().maxTokens)
        assertEquals(1024, backend.requests.single().thinkingBudget)
        // A runtime that forces reasoning off reserves nothing extra.
        val forcedOff = FakeBackend(LlmCompletion(verified), thinking = { 0 })
        SummaryHarness.summarize(forcedOff, SummaryPrompt.compile(transcript(), 24576), 24576, thinkingBudget = 1024)
        assertEquals(1600, forcedOff.requests.single().maxTokens)
    }

    @Test fun compilePassesShortTranscriptsThroughAndCompressesLongOnesLikeTheReference() {
        val short = SummaryPrompt.compile(transcript(), ctxSize = 16384)
        assertFalse(short.compressed)
        assertEquals(transcript().trim(), short.text)
        val case = parity.getJSONObject("compile_long")
        val long = SummaryPrompt.compile(
            parity.getJSONObject("sketch").getString("transcript"),
            case.getInt("ctx_size"),
            case.getInt("max_output_tokens")
        )
        assertEquals(case.getBoolean("compressed"), long.compressed)
        assertEquals(case.getString("text"), long.text)
        assertEquals(case.getInt("estimated_tokens"), long.estimatedTokens)
        assertEquals(case.getInt("original_estimated_tokens"), long.originalEstimatedTokens)
        assertTrue(long.text.contains("March 14 cutover is cancelled"))
    }

    @Test fun compressorAndTrimMatchTheReference() {
        val compress = parity.getJSONObject("compress")
        val text = compress.getString("transcript")
        assertEquals(
            compress.getString("expected"),
            TranscriptCompressor.compress(text, compress.getInt("budget"), TokenCounter.ESTIMATE)
        )
        assertEquals(
            compress.getString("unbudgeted"),
            TranscriptCompressor.compress(text, Int.MAX_VALUE, TokenCounter.ESTIMATE)
        )
        val trim = parity.getJSONObject("trim")
        assertEquals(
            trim.getString("expected"),
            TranscriptCompressor.trimToBudget(trim.getString("text"), trim.getInt("budget"), TokenCounter.ESTIMATE)
        )
    }

    @Test fun overflowNeverSilentlyDropsDecisions() {
        val decisions = (1..200).joinToString("\n") { "Anna: We decided item $it is approved for the release." }
        val error = runCatching {
            TranscriptCompressor.fit(
                decisions,
                500,
                TokenCounter.ESTIMATE,
                "en"
            )
        }.exceptionOrNull()
        assertTrue(error is BudgetExceededException)
        val japanese = (1..200).joinToString("\n") { "田中: 第${it}項目は承認されました。" }
        assertTrue(
            runCatching {
                TranscriptCompressor.fit(
                    japanese,
                    500,
                    TokenCounter.ESTIMATE,
                    "unknown"
                )
            }.exceptionOrNull() is BudgetExceededException
        )
        assertTrue(
            runCatching {
                SummaryPrompt.compile(
                    transcript(),
                    ctxSize = 2000
                )
            }.exceptionOrNull() is ContextBudgetException
        )
    }

    @Test fun tokenCounterUsesTheBackendTokenizerAndNeverUndercountsWithout() {
        assertEquals(7, TokenCounter.ESTIMATE.count("perché"))
        assertEquals(9, TokenCounter.ESTIMATE.count("会議録"))
        assertEquals(4, TokenCounter.ESTIMATE.count("😀"))
        val exact = object : LlmBackend {
            override fun countTokens(text: String) = text.length / 4
            override fun complete(request: LlmRequest) = error("unused")
        }
        assertEquals(2, TokenCounter.of(exact).count("12345678"))
    }

    // This timeout only stops a hung test; CPU work and its scaling are the criteria (D88, BUG-CLASSES #1).
    @Test(timeout = 300_000)
    fun compileAndVerifyScaleLinearlyOnLongTranscripts() {
        val clock = ManagementFactory.getThreadMXBean()
        assertTrue(clock.isCurrentThreadCpuTimeSupported)
        val wasEnabled = clock.isThreadCpuTimeEnabled
        if (!wasEnabled) clock.isThreadCpuTimeEnabled = true
        try {
            fun meeting(turns: Int) = (0 until turns).joinToString("\n") { i ->
                val speaker = listOf("Anna", "Bob", "Chiara")[i % 3]
                if (i % 400 == 0) {
                    "$speaker: We decided the ledger item $i is approved."
                } else {
                    "$speaker: The export number $i matches region ${i % 7}."
                }
            }
            fun work(turns: Int): Long {
                val text = meeting(turns)
                val began = clock.currentThreadCpuTime
                val compiled = SummaryPrompt.compile(text, ctxSize = 16384)
                SummaryVerifier.verify(text)
                TitleSketch.build(text)
                assertTrue(compiled.compressed)
                return clock.currentThreadCpuTime - began
            }
            work(2_000)
            // About 11 hours of speech is 100k words: 12k turns of 8 words.
            val half = List(3) { work(6_000) }.sorted()[1]
            val full = List(3) { work(12_000) }.sorted()[1]
            val growth = full.toDouble() / half
            println("compile + verify + sketch CPU ns: half=$half full=$full; 2N/N=$growth")
            if (System.getenv("CASSINI_PERF_GATE") == "1") assertTrue("CPU grows $growth times", growth < 3.5)
        } finally {
            if (!wasEnabled) clock.isThreadCpuTimeEnabled = false
        }
    }

    private fun transcript() = parity.getJSONObject("speakers").getString("transcript")
}
