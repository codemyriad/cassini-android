package io.codemyriad.zirmeto.core.llm

import io.codemyriad.zirmeto.core.llm.HarnessParity.objects
import io.codemyriad.zirmeto.core.llm.HarnessParity.sha256
import io.codemyriad.zirmeto.core.llm.HarnessParity.stringOrNull
import io.codemyriad.zirmeto.core.llm.HarnessParity.strings
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        assertEquals(
            "Speakers: Anna, Bob O'Neil, Chiara\n\nSummary:\n$summary" +
                MeetingTitles.TITLE_ANCHOR_HEADER + MeetingTitles.buildTitleAnchor(compiled.text),
            request.messages[1].content,
        )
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
        assertTrue(backend.requests.single().messages[0].content.contains("in Italian,"))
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
            return backend.requests.single().messages[1].content
                .substringBefore(MeetingTitles.TITLE_ANCHOR_HEADER)
                .removePrefix(prefix)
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

    @Test fun stageTwoSchemaRequiresCandidatesAndBestTitle() {
        val root = JSONObject(MeetingTitles.TITLE_SCHEMA)
        val jsonSchema = root.getJSONObject("json_schema")
        assertTrue(jsonSchema.getBoolean("strict"))
        val schema = jsonSchema.getJSONObject("schema")
        assertEquals(listOf("candidates", "best_title"), schema.getJSONArray("required").strings())
        assertFalse(schema.getBoolean("additionalProperties"))
        val props = schema.getJSONObject("properties")
        assertEquals("string", props.getJSONObject("best_title").getString("type"))
        val cands = props.getJSONObject("candidates")
        assertEquals(3, cands.getInt("minItems"))
        assertEquals(3, cands.getInt("maxItems"))
    }

    @Test fun stageTwoHonorsSanitizedBestTitleOverMoreSpecificCandidate() {
        val compiled = SummaryPrompt.compile(transcript, 16384)
        val backend = FakeBackend(
            LlmCompletion(
                """{"candidates": ["Three-Tier Local LLM Selector Rollout Plan", "Tiers Catalog", "RAM Probe Wiring"], """ +
                    """"best_title": "Tiers Catalog Schema"}""",
            ),
        )
        val result = MeetingTitles.refine(backend, compiled, summary, 16384)
        assertEquals("Tiers Catalog Schema", result.refined)
        assertEquals("Three-Tier Local LLM Selector Rollout Plan", result.candidates.first())

        val formatted = FakeBackend(
            LlmCompletion(
                """{"candidates": ["Weekly Sync", "Update", "Notes"], "best_title": "**\"Tiers Catalog Schema\"**"}""",
            ),
        )
        assertEquals("Tiers Catalog Schema", MeetingTitles.refine(formatted, compiled, summary, 16384).refined)
    }

    @Test fun stageTwoInvalidBestTitleFallsBackToCandidateValidator() {
        val compiled = SummaryPrompt.compile(transcript, 16384)
        val candidates = """["Weekly Sync", "Tiers Catalog Schema Publication", "Notes"]"""
        for (badBest in listOf(
            "Weekly Sync",
            "",
            "   ",
            "Anna Chiara",
            "Tier ".repeat(12).trim(),
            "2026-12-14",
            "会议纪要",
        )) {
            val backend = FakeBackend(
                LlmCompletion("""{"candidates": $candidates, "best_title": "$badBest"}"""),
            )
            assertEquals(
                "bad best_title=$badBest",
                "Tiers Catalog Schema Publication",
                MeetingTitles.refine(backend, compiled, summary, 16384).refined,
            )
        }
        val nonString = FakeBackend(
            LlmCompletion("""{"candidates": ["Weekly Sync", "RAM Probe Wiring Plan", "Notes"], "best_title": 42}"""),
        )
        assertEquals("RAM Probe Wiring Plan", MeetingTitles.refine(nonString, compiled, summary, 16384).refined)

        val allInvalid = FakeBackend(
            LlmCompletion("""{"candidates": ["Weekly Sync", "Update", "Notes"], "best_title": "Meeting Summary"}"""),
        )
        assertNull(MeetingTitles.refine(allInvalid, compiled, summary, 16384, instant = null).refined)
    }

    @Test fun stageTwoLegacyAndFastTitleShapesParseBackwardCompatibly() {
        val legacyJson = """{"candidates": ["Weekly Sync", "Local LLM Tier Catalog Plan", "Tiers"]}"""
        assertEquals(
            ParsedTitleReply(listOf("Weekly Sync", "Local LLM Tier Catalog Plan", "Tiers"), ""),
            MeetingTitles.parseTitleReply(legacyJson),
        )
        assertEquals(
            listOf("Weekly Sync", "Local LLM Tier Catalog Plan", "Tiers"),
            MeetingTitles.parseCandidates(legacyJson),
        )
        val compiled = SummaryPrompt.compile(transcript, 16384)
        assertEquals(
            "Local LLM Tier Catalog Plan",
            MeetingTitles.refine(FakeBackend(LlmCompletion(legacyJson)), compiled, summary, 16384).refined,
        )
        val fastShape = """Sure!
```json
{"title_candidates": ["RAM Probe Wiring Plan"], "best_title": "Tiers Catalog Schema"}
```"""
        assertEquals(
            ParsedTitleReply(listOf("RAM Probe Wiring Plan"), "Tiers Catalog Schema"),
            MeetingTitles.parseTitleReply(fastShape),
        )
        assertEquals(
            ParsedTitleReply(emptyList(), "Tiers Catalog Schema"),
            MeetingTitles.parseTitleReply("""{"best_title": "Tiers Catalog Schema"}"""),
        )
        assertEquals(
            ParsedTitleReply(listOf("RAM Probe Wiring Plan", "Sync"), ""),
            MeetingTitles.parseTitleReply("1. RAM Probe Wiring Plan\n2. Sync"),
        )
    }

    @Test fun stageTwoGroundedPromptAndTranscriptAnchorReachModel() {
        val longTranscript = buildLongTranscript()
        val compiled = SummaryPrompt.compile(longTranscript, 32768)
        val backend = FakeBackend(
            LlmCompletion(
                """{"candidates": ["Saturn Sync Engine Cutover", "Cutover Plan", "Wave 11"], """ +
                    """"best_title": "Saturn Sync Engine Cutover"}""",
            ),
        )
        MeetingTitles.refine(backend, compiled, summary, 32768)
        val request = backend.requests.single()
        val system = request.messages[0].content
        for (phrase in listOf(
            "best_title",
            "3-7 words",
            "<= 24",
            "explicitly stated",
            "Never invent",
            "only discussed",
            "Plain text only",
        )) {
            assertTrue("missing phrase: $phrase", system.contains(phrase))
        }
        val user = request.messages[1].content
        assertTrue(user.startsWith("Speakers: Alice, Bob\n\nSummary:\n# Meeting Summary"))
        assertTrue(user.contains(MeetingTitles.TITLE_ANCHOR_HEADER))
        val anchor = user.substringAfter(MeetingTitles.TITLE_ANCHOR_HEADER)
        assertTrue(anchor.length <= MeetingTitles.TITLE_ANCHOR_MAX_CHARS)
        assertTrue(anchor.contains("Alice: Today we decide the Saturn Sync Engine cutover plan."))
        assertTrue(anchor.contains("Alice: Closing: the Saturn Sync Engine cutover moves to Wave 11."))
        assertFalse(anchor.contains("Filler discussion item 75 "))
    }

    @Test fun titleAnchorHandlesShortLongSingleLineAndSurrogates() {
        val shortAnchor = MeetingTitles.buildTitleAnchor(transcript)
        assertFalse(shortAnchor.contains("[00:"))
        assertFalse(shortAnchor.contains("[...]"))
        assertTrue(shortAnchor.startsWith("Anna: Hi everyone"))
        assertTrue(shortAnchor.endsWith("Chiara: Bye"))
        assertEquals("", MeetingTitles.buildTitleAnchor(""))
        assertEquals("", MeetingTitles.buildTitleAnchor(transcript, maxChars = 0))

        val longTranscript = buildLongTranscript()
        val anchor = MeetingTitles.buildTitleAnchor(longTranscript)
        assertTrue(anchor.length <= MeetingTitles.TITLE_ANCHOR_MAX_CHARS)
        assertTrue(anchor.contains(MeetingTitles.TITLE_ANCHOR_GAP))
        val head = anchor.substringBefore(MeetingTitles.TITLE_ANCHOR_GAP)
        val tail = anchor.substringAfter(MeetingTitles.TITLE_ANCHOR_GAP)
        assertTrue(head.startsWith("Alice: Today we decide the Saturn Sync Engine cutover plan."))
        assertTrue(tail.endsWith("Alice: Closing: the Saturn Sync Engine cutover moves to Wave 11."))
        for (cap in listOf(60, 200, 777, 1200, 3000)) {
            assertTrue("cap=$cap", MeetingTitles.buildTitleAnchor(longTranscript, maxChars = cap).length <= cap)
        }
        val oneLine = "[00:00] Alice: " + (0 until 3000).joinToString(" ") { "word$it" }
        val clipped = MeetingTitles.buildTitleAnchor(oneLine)
        assertTrue(clipped.length <= MeetingTitles.TITLE_ANCHOR_MAX_CHARS)
        assertTrue(clipped.startsWith("Alice: word0 word1"))
        assertTrue(clipped.endsWith("word2998 word2999"))
        assertTrue(clipped.contains("…\n[...]\n…"))

        val supplementary = "[00:00] Alice: " + "\uD840\uDC00\uD840\uDC01\uD840\uDC02".repeat(1000)
        val safeAnchor = MeetingTitles.buildTitleAnchor(supplementary, maxChars = 200)
        assertTrue(safeAnchor.length <= 200)
        assertTrue(safeAnchor.isWellFormedUtf16())
    }

    @Test fun titleAnchorCostIsBoundedOnElevenHourTranscript() {
        val opening = "[00:00] Alice: We kick off the Saturn Sync Engine cutover."
        val closing = "[10:59:59] Bob: Final call: Saturn Sync Engine cutover ships in Wave 11."
        val filler = "[01:00:00] Carol: " + "lorem ipsum dolor sit amet consectetur ".repeat(3)
        val small = (listOf(opening) + List(200) { filler } + listOf(closing)).joinToString("\n")
        val huge = (listOf(opening) + List(6000) { filler } + listOf(closing)).joinToString("\n")
        assertTrue(TextRules.splitWords(huge).size > 100_000)
        val hugeAnchor = MeetingTitles.buildTitleAnchor(huge)
        assertEquals(MeetingTitles.buildTitleAnchor(small), hugeAnchor)
        assertTrue(hugeAnchor.contains("Final call"))
    }

    @Test fun stageTwoAnchorAndSummaryStrictlyFitContextBudget() {
        val longTranscript = buildLongTranscript()
        val compiled = SummaryPrompt.compile(longTranscript, 32768)
        val longSummary = summary + "\n- Extra key point about the Saturn Sync Engine.".repeat(200)
        val reply = """{"candidates": ["Saturn Sync Engine Cutover", "Sync", "Notes"], """ +
            """"best_title": "Saturn Sync Engine Cutover"}"""
        for (ctxSize in listOf(1400, 1800, 2400, 4096, 24576)) {
            val backend = FakeBackend(LlmCompletion(reply))
            val result = MeetingTitles.refine(backend, compiled, longSummary, ctxSize)
            assertEquals("Saturn Sync Engine Cutover", result.refined)
            val request = backend.requests.single()
            val system = request.messages[0].content
            val user = request.messages[1].content
            val promptTokens = TokenCounter.ESTIMATE.count(system) + TokenCounter.ESTIMATE.count(user)
            assertTrue(
                "ctxSize=$ctxSize",
                promptTokens + request.maxTokens + SummaryPrompt.FRAMING_TOKENS <= ctxSize,
            )
            val prefixAndSummary = user.substringBefore(MeetingTitles.TITLE_ANCHOR_HEADER)
            val anchor = user.substringAfter(MeetingTitles.TITLE_ANCHOR_HEADER)
            assertTrue("ctxSize=$ctxSize", anchor.isNotEmpty())
            val fixed = TokenCounter.ESTIMATE.count(system) +
                TokenCounter.ESTIMATE.count("Speakers: Alice, Bob\n\nSummary:\n") +
                TokenCounter.ESTIMATE.count(MeetingTitles.TITLE_ANCHOR_HEADER) +
                SummaryPrompt.FRAMING_TOKENS
            val available = ctxSize - request.maxTokens - fixed
            assertTrue("ctxSize=$ctxSize", TokenCounter.ESTIMATE.count(anchor) <= available / 3)
            assertTrue("ctxSize=$ctxSize", prefixAndSummary.contains("## Overview"))
        }

        // Custom backend token counter is respected for both anchor and summary budgeting.
        val wordBackend = object : LlmBackend {
            val requests = ArrayList<LlmRequest>()
            override fun countTokens(text: String): Int = TextRules.splitWords(text).size
            override fun complete(request: LlmRequest): LlmCompletion {
                requests += request
                return LlmCompletion(reply)
            }
        }
        MeetingTitles.refine(wordBackend, compiled, summary, ctxSize = 900)
        val wordRequest = wordBackend.requests.single()
        val totalWords = wordRequest.messages.sumOf { TextRules.splitWords(it.content).size }
        assertTrue(totalWords + wordRequest.maxTokens + SummaryPrompt.FRAMING_TOKENS <= 900)
        val wordUser = wordRequest.messages[1].content
        assertTrue(wordUser.contains("Alice: Today we decide the Saturn Sync Engine cutover plan."))

        // Tiny ctxSize throws ContextBudgetException without calling the backend.
        val tinyBackend = FakeBackend()
        val error = runCatching {
            MeetingTitles.refine(tinyBackend, compiled, summary, ctxSize = 600)
        }.exceptionOrNull()
        assertTrue(error is ContextBudgetException)
        assertTrue(tinyBackend.requests.isEmpty())
    }

    private fun buildLongTranscript(): String = (
        listOf("[00:00] Alice: Today we decide the Saturn Sync Engine cutover plan.") +
            (1 until 150).map { i ->
                val sec = (i % 60).toString().padStart(2, '0')
                "[00:$sec] Bob: Filler discussion item $i about unrelated scheduling details."
            } +
            listOf("[59:59] Alice: Closing: the Saturn Sync Engine cutover moves to Wave 11.")
        ).joinToString("\n")
}
