package io.codemyriad.cassini.core.llm

import io.codemyriad.cassini.core.llm.HarnessParity.objects
import io.codemyriad.cassini.core.llm.HarnessParity.sha256
import io.codemyriad.cassini.core.llm.HarnessParity.stringOrNull
import io.codemyriad.cassini.core.llm.HarnessParity.strings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2-stage progressive titles: the instant sketch title, the refined 3-candidate title and their validation. */
class MeetingTitlesTest {
    private val parity = HarnessParity.json
    private val speakers = listOf("Anna", "Bob O'Neil", "Chiara")
    private val transcript = parity.getJSONObject("speakers").getString("transcript")
    private val summary = parity.getJSONObject("verify").getJSONObject("ok").getString("summary")

    @Test fun titlePromptsMatchTheReference() {
        val prompts = parity.getJSONObject("prompts")
        assertEquals(prompts.getString("instant_system_sha256"), sha256(MeetingTitles.INSTANT_SYSTEM_PROMPT))
        assertEquals(prompts.getString("refined_system_sha256"), sha256(MeetingTitles.refinedSystemPrompt("Italian")))
        assertEquals(
            prompts.getString("instant_user"),
            MeetingTitles.instantMessages("Speakers: Anna", "it")[1].content
        )
    }

    @Test fun sanitizerAndValidatorMatchTheReference() {
        for (case in parity.getJSONArray("titles").objects()) {
            val raw = case.getString("raw")
            val clean = TitleRules.sanitize(raw)
            assertEquals(raw, case.getString("sanitized"), clean)
            assertEquals(raw, case.stringOrNull("reason"), TitleRules.validate(clean, speakers))
            assertEquals(raw, case.getJSONArray("specific").strings(), TitleRules.specificWords(clean, speakers))
            val candidate = case.getJSONArray("candidate")
            val score = TitleRules.specificity(raw, speakers)
            assertEquals(raw, candidate.getBoolean(0), score != null)
            if (score != null) assertEquals(raw, candidate.getInt(1), score)
        }
    }

    @Test fun rankingPrefersTheMostSpecificCandidate() {
        val pick = parity.getJSONObject("pick_best")
        assertEquals(
            pick.getString("expected"),
            TitleRules.pickBest(pick.getJSONArray("candidates").strings(), speakers)
        )
        assertNull(TitleRules.pickBest(listOf("Weekly Sync", "Team Update", "Riunione settimanale"), speakers))
        for (case in parity.getJSONArray("select_fast").objects()) {
            val reply = case.getJSONObject("reply")
            val selected = TitleRules.selectFastTitle(
                reply.getString("best_title"),
                reply.getJSONArray("title_candidates").strings(),
                speakers
            )
            assertEquals(case.getString("expected"), selected)
        }
    }

    @Test fun candidateParsingMatchesTheReference() {
        for (case in parity.getJSONArray("parse").objects()) {
            assertEquals(
                case.getString("raw"),
                case.getJSONArray("candidates").strings(),
                MeetingTitles.parseCandidates(case.getString("raw"))
            )
        }
    }

    @Test fun sketchMatchesTheReference() {
        val sketch = parity.getJSONObject("sketch")
        assertEquals(sketch.getString("short_expected"), TitleSketch.build(transcript))
        assertEquals(sketch.getString("expected"), TitleSketch.build(sketch.getString("transcript")))
        val turns = sketch.getJSONArray("turns")
        assertEquals(
            List(turns.length()) { turns.getJSONArray(it).let { pair -> pair.getString(0) to pair.getString(1) } },
            TitleSketch.turns(transcript)
        )
        assertTrue(TitleSketch.cost(TitleSketch.build(sketch.getString("transcript"))) <= TitleSketch.HARD_CAP)
        assertEquals("", TitleSketch.build(""))
    }

    @Test fun stageOneDeliversADraftTitleFromTheOpeningSketch() {
        val compiled = SummaryPrompt.compile(transcript, 16384)
        val reply = """{"title_candidates": ["Weekly Sync", "Orion billing migration", "Stripe cutover"], """ +
            """"best_title": "Orion billing migration"}"""
        val backend = FakeBackend(LlmCompletion("```json\n$reply\n```"))
        assertEquals("Orion billing migration", MeetingTitles.instant(backend, compiled, 16384))
        val request = backend.requests.single()
        assertEquals(96, request.maxTokens)
        assertEquals(0, request.thinkingBudget)
        assertEquals(0.0, request.temperature, 0.0)
        assertTrue(
            request.messages[1].content.startsWith("Transcript sketch:\nSpeakers: Anna, Chiara, Bob O'Neil\nOpening:")
        )
        assertTrue(request.messages[1].content.endsWith("Title language: English"))
    }

    @Test fun stageOneNeverPromotesRawJsonTruncationOrReasoning() {
        val compiled = SummaryPrompt.compile(transcript, 16384)
        fun instant(reply: LlmCompletion) = MeetingTitles.instant(FakeBackend(reply), compiled, 16384)
        assertNull(instant(LlmCompletion("""{"title_candidates": ["Weekly Sync"], "best_title": "Team Meeting"}""")))
        assertNull(instant(LlmCompletion("Orion billing migration", LlmCompletion.FINISH_LENGTH)))
        assertNull(instant(LlmCompletion("<think>Orion billing migration would be good")))
        assertEquals("Orion billing migration", instant(LlmCompletion("Orion billing migration")))
    }

    @Test fun stageTwoPicksTheBestOfThreeJsonCandidatesFromTheSummary() {
        val compiled = SummaryPrompt.compile(transcript, 16384)
        val backend = FakeBackend(
            LlmCompletion(
                """{"candidates": ["Meeting Summary", "Orion cutover postponed", "Orion billing cutover postponed until audit"]}"""
            ),
        )
        val result = MeetingTitles.refine(backend, compiled, summary, 16384, instant = "Orion billing migration")
        assertEquals("Orion billing cutover postponed until audit", result.refined)
        assertEquals(3, result.candidates.size)
        assertEquals("Orion billing migration", result.instant)
        val request = backend.requests.single()
        assertEquals(MeetingTitles.TITLE_SCHEMA, request.responseFormat)
        assertEquals(160, request.maxTokens)
        assertTrue(request.messages[0].content.contains("3 distinct candidate titles in English"))
        assertEquals("Speakers: Anna, Bob O'Neil, Chiara\n\nSummary:\n$summary", request.messages[1].content)
    }

    @Test fun stageTwoFallsBackToTheInstantTitleAndNeverToEnglishFiller() {
        val compiled = SummaryPrompt.compile(transcript, 16384)
        val truncated = FakeBackend(LlmCompletion("""{"candidates": ["Orion""", LlmCompletion.FINISH_LENGTH))
        assertEquals(
            "Orion billing migration",
            MeetingTitles.refine(truncated, compiled, summary, 16384, "Orion billing migration").refined
        )
        val generic =
            FakeBackend(LlmCompletion("""{"candidates": ["Weekly Sync", "Team Update", "Meeting Summary"]}"""))
        val none = MeetingTitles.refine(generic, compiled, summary, 16384, instant = null)
        assertNull("the app keeps its own localized default name", none.refined)
    }

    @Test fun titlesKeepTheTranscriptLanguage() {
        val italian = parity.getJSONObject("language").getString("it_text")
        val compiled = SummaryPrompt.compile(italian, 16384)
        assertEquals("Italian", compiled.languageName)
        val backend =
            FakeBackend(
                LlmCompletion(
                    """{"candidates": ["Riunione settimanale", "Rilascio di Saturn 2.4 e demo Ferretti", "Aggiornamento"]}"""
                )
            )
        val result = MeetingTitles.refine(
            backend,
            compiled,
            "# Meeting Summary\n\n## Overview\n\nRilascio slittato.",
            16384
        )
        assertEquals("Rilascio di Saturn 2.4 e demo Ferretti", result.refined)
        assertTrue(backend.requests.single().messages[0].content.contains("in Italian."))
        val cjk = TitleRules.pickBest(listOf("会議", "Orionの請求移行計画"), emptyList())
        assertEquals("Orionの請求移行計画", cjk)
    }

    /** D-1473: Stage 2 sends at most 4500 code points of the summary and never splits a surrogate pair. */
    @Test fun stageTwoCutsALongCjkSummaryOnACodePointBoundary() {
        val compiled = SummaryPrompt.compile(transcript, 16384)
        val prefix = "Speakers: Anna, Bob O'Neil, Chiara\n\nSummary:\n"
        fun sent(summary: String, ctxSize: Int): String {
            val backend = FakeBackend(LlmCompletion("""{"candidates": ["Orion billing cutover postponed"]}"""))
            MeetingTitles.refine(backend, compiled, summary, ctxSize)
            return backend.requests.single().messages[1].content.removePrefix(prefix)
        }
        // CJK Extension B ideographs are two UTF-16 units each; a cut by char index would leave half of one.
        val supplementary = "\uD840\uDC00\uD840\uDC01\uD840\uDC02".repeat(2000)
        val wide = sent(supplementary, 32768)
        assertEquals(4500, wide.codePointCount(0, wide.length))
        assertEquals(supplementary.substring(0, supplementary.offsetByCodePoints(0, 4500)), wide)
        assertTrue(wide.isWellFormedUtf16())
        val bmp = "請求移行計画を監査後に延期".repeat(500)
        assertEquals(bmp.substring(0, 4500), sent(bmp, 32768))
        // A small context trims further, still on code point boundaries and within the byte budget.
        val tight = sent(supplementary, 2048)
        assertTrue(tight.isNotEmpty() && tight.length < wide.length)
        assertTrue(tight.isWellFormedUtf16())
    }

    /** CJK titles are counted in code points without spaces: 4 to 28 pass, longer ones are rejected, never cut. */
    @Test fun cjkTitleLengthIsBoundedAndOverlongCandidatesAreSkipped() {
        val ideographs = "請求移行計画監査延期決定顧客契約更新予算承認会計締切配信開始準備完了"
        fun title(length: Int) = ideographs.substring(0, length)
        assertNull(TitleRules.specificity(title(3), emptyList()))
        assertEquals(4, TitleRules.specificity(title(4), emptyList()))
        assertEquals(28, TitleRules.specificity(title(28), emptyList()))
        assertNull(TitleRules.specificity(title(29), emptyList()))
        val spaced = title(14) + " " + title(28).substring(14)
        assertEquals("spaces do not count", 28, TitleRules.specificity(spaced, emptyList()))
        assertNull("generic CJK", TitleRules.specificity("会议纪要", emptyList()))
        assertNull("generic Korean", TitleRules.specificity("회의록", emptyList()))
        assertEquals(7, TitleRules.specificity("결제 시스템 이전", emptyList()))
        val compiled = SummaryPrompt.compile(transcript, 16384)
        val backend = FakeBackend(LlmCompletion("""{"candidates": ["${title(29)}", "会議", "${title(10)}"]}"""))
        val result = MeetingTitles.refine(backend, compiled, summary, 16384)
        assertEquals(title(10), result.refined)
        assertEquals(3, result.candidates.size)
    }

    /** Broken, mistyped or chatty JSON never becomes a title: the parser falls back, then Stage 2 keeps Stage 1. */
    @Test fun malformedTitleJsonFallsBackWithoutPromotingRawText() {
        assertEquals(emptyList<String>(), MeetingTitles.parseCandidates("""{"candidates": ["Orion billing", "Stripe"""))
        assertEquals(emptyList<String>(), MeetingTitles.parseCandidates("""{"candidates": "Orion billing cutover"}"""))
        assertEquals(
            listOf("Orion billing cutover"),
            MeetingTitles.parseCandidates("""{"candidates": [42, null, "  Orion billing cutover ", "", true]}""")
        )
        assertEquals(
            listOf("Orion billing cutover", "Stripe webhook retries"),
            MeetingTitles.parseCandidates(
                "Sure! Here are the titles:\n{\"candidates\": [\"Orion billing cutover\", \"Stripe webhook retries\"]}" +
                    "\nLet me know if you need more."
            )
        )
        assertEquals(
            listOf("Orion billing cutover", "Stripe webhook retries"),
            MeetingTitles.parseCandidates(
                "Here are three options:\n1. Orion billing cutover\n2) \"Stripe webhook retries\"",
            ),
        )
        val compiled = SummaryPrompt.compile(transcript, 16384)
        for (reply in listOf(
            """{"candidates": ["Orion billing cutover", "Stripe""",
            """{"candidates": "Orion billing cutover"}""",
            """{"candidates": []}""",
            "",
        )) {
            val backend = FakeBackend(LlmCompletion(reply))
            val result = MeetingTitles.refine(backend, compiled, summary, 16384, instant = "Orion billing migration")
            assertEquals(reply, "Orion billing migration", result.refined)
        }
        fun instant(reply: String) = MeetingTitles.instant(FakeBackend(LlmCompletion(reply)), compiled, 16384)
        assertNull(instant("""{"best_title": "Orion billing migration", "title_candidates": ["""))
        assertNull(instant("""["Orion billing migration"]"""))
        assertEquals(
            "a non-string best_title falls back to the candidates",
            "Stripe webhook retries",
            instant("""{"best_title": 7, "title_candidates": ["Weekly Sync", "Stripe webhook retries"]}""")
        )
    }

    /** A model that echoes the prompt's JSON template or an English placeholder yields no title at either stage. */
    @Test fun echoedTitlePlaceholdersAreRejected() {
        val compiled = SummaryPrompt.compile(transcript, 16384)
        val instantEcho = """{"title_candidates": ["...", "...", "..."], "best_title": "..."}"""
        assertNull(MeetingTitles.instant(FakeBackend(LlmCompletion(instantEcho)), compiled, 16384))
        for (echo in listOf(
            """{"candidates": ["...", "...", "..."]}""",
            """{"candidates": ["Untitled Meeting", "Meeting Summary", "Title: Meeting"]}""",
        )) {
            val none = MeetingTitles.refine(FakeBackend(LlmCompletion(echo)), compiled, summary, 16384)
            assertNull(echo, none.refined)
            val backend = FakeBackend(LlmCompletion(echo))
            val kept = MeetingTitles.refine(backend, compiled, summary, 16384, instant = "Orion billing migration")
            assertEquals(echo, "Orion billing migration", kept.refined)
        }
    }

    private fun String.isWellFormedUtf16(): Boolean = String(toByteArray(Charsets.UTF_8), Charsets.UTF_8) == this

    @Test fun pipelineDeliversTheInstantTitleBeforeTheSummaryRequest() {
        val events = ArrayList<String>()
        val backend = object : LlmBackend {
            val replies = ArrayDeque(
                listOf(
                    LlmCompletion("""{"title_candidates": [], "best_title": "Orion billing migration"}"""),
                    LlmCompletion(summary),
                    LlmCompletion(
                        """{"candidates": ["Orion cutover postponed until audit", "Weekly Sync", "Update"]}"""
                    ),
                ),
            )
            override fun complete(request: LlmRequest): LlmCompletion {
                events += if (request.responseFormat != null) "refine" else if (request.maxTokens == 96) "instant" else "summary"
                return replies.removeFirst()
            }
        }
        val launch = LlamaLaunch(16384, "q8_0", true, 0)
        val result = SummaryHarness.run(backend, transcript, launch) { events += "draft:$it" }
        assertEquals(listOf("instant", "draft:Orion billing migration", "summary", "refine"), events)
        assertEquals("Orion cutover postponed until audit", result.titles.refined)
        assertEquals(1, result.summary.passes)
        assertNotNull(result.compiled)
        val noDraft =
            FakeBackend(
                LlmCompletion(summary),
                LlmCompletion("""{"candidates": ["Orion cutover postponed until audit"]}""")
            )
        assertEquals(
            "Orion cutover postponed until audit",
            SummaryHarness.run(noDraft, transcript, launch).titles.refined
        )
        assertEquals(2, noDraft.requests.size)
    }
}
