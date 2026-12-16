package io.codemyriad.cassini.core.llm

import io.codemyriad.cassini.core.models.ArtifactFetcher
import io.codemyriad.cassini.core.models.ModelCatalog

/**
 * Standalone title refinement (D-1530, D-1535): one short `title-v2-hybrid` request over the opening and closing of
 * the transcript, with no summary. The small model may propose only what the meeting says: a candidate with a word or
 * number that the transcript does not contain is dropped, and with no candidate left the note keeps the title it has.
 */
object TitleRefinement {
    private const val UNKNOWN_LANGUAGE = "the main language of the transcript"
    private const val OUTPUT_TOKENS = 160
    private const val BYTES_PER_GIB = 1024.0 * 1024.0 * 1024.0
    private const val MIN_STEM = 4
    private const val MAX_ENDING = 3
    private val APOSTROPHES = Regex("['’]")
    private val CJK = Regex("[\\u3040-\\u30ff\\u3400-\\u4dbf\\u4e00-\\u9fff\\uac00-\\ud7af]")

    /**
     * The launch settings and resource floors of [ModelCatalog.TITLE_REFINEMENT]. It is not a tier of the shared
     * catalog: it must never be selected for a summary. The peak was measured through libcassini_llama.
     */
    @Suppress("MagicNumber") // Measured peak, with room for the rest of the phone in the floor.
    val TIER = ModelCatalog.TITLE_REFINEMENT.let { model ->
        LlmTier(
            id = "title-only",
            rank = 0,
            label = "Title refinement",
            minFreeRamGib = 1.5,
            minVramGib = null,
            minDiskGib = (model.installBytes + ArtifactFetcher.SLACK_BYTES) / BYTES_PER_GIB,
            model = LlmModelSpec(
                id = model.id,
                family = "qwen3.5",
                quant = "Q4_K_M",
                diskGib = model.artifactBytes / BYTES_PER_GIB,
                peakRssGib = 0.9,
                ctxSize = 4096,
                kvCache = "q8_0",
                flashAttn = true,
                thinkingBudget = 0,
                temperature = 0.0,
            ),
        )
    }

    /** A title for [text] (speaker-labelled lines), or null when no candidate is valid and grounded. */
    fun refine(backend: LlmBackend, text: String, ctxSize: Int): String? {
        val speakers = TranscriptText.speakers(text)
        val language = TranscriptText.languageName(TranscriptText.detectLanguage(text)) ?: UNKNOWN_LANGUAGE
        val system = MeetingTitles.refinedSystemPrompt(language)
        val roster = speakers.joinToString(", ").ifEmpty { "Unknown" }
        val header = "Speakers: $roster${MeetingTitles.TITLE_ANCHOR_HEADER}"
        val counter = TokenCounter.of(backend)
        val fixed = counter.count(system) + counter.count(header) + SummaryPrompt.FRAMING_TOKENS
        val available = ctxSize - OUTPUT_TOKENS - fixed
        if (available <= 0) throw ContextBudgetException("Insufficient context budget for a title: ctx_size=$ctxSize")
        val anchor = TranscriptCompressor.trimToBudget(MeetingTitles.buildTitleAnchor(text), available, counter)
        val reply = backend.complete(
            LlmRequest(
                messages = listOf(LlmMessage.system(system), LlmMessage.user(header + anchor)),
                maxTokens = OUTPUT_TOKENS,
                temperature = 0.0,
                thinkingBudget = 0,
                responseFormat = MeetingTitles.TITLE_SCHEMA,
            ),
        )
        return if (reply.truncated) null else select(reply.content, text, speakers)
    }

    internal fun select(reply: String, transcript: String, speakers: List<String>): String? {
        val parsed = MeetingTitles.parseTitleReply(reply)
        val evidence = Evidence(transcript)
        fun grounded(title: String) = evidence.supports(TitleRules.sanitize(title), speakers)
        val best = parsed.bestTitle.takeIf(::grounded)
        return TitleRules.selectRefinedTitle(best, parsed.candidates.filter(::grounded), speakers)
    }

    /** The transcript's distinct folded words, collected in one pass. */
    private class Evidence(private val transcript: String) {
        private val words: Set<String> = TextRules.WORD.findAll(transcript)
            .flatMap { it.value.split(APOSTROPHES) }
            .mapTo(HashSet(), TitleRules::fold)

        /** Folded like the title's words, so a decomposed or half-width transcript still matches. */
        private val folded by lazy { TitleRules.fold(transcript) }

        fun supports(title: String, speakers: List<String>): Boolean {
            val numbers = TextRules.WORD.findAll(title).map { it.value }.filter { it.all(Char::isDigit) }
            return (numbers + TitleRules.specificWords(title, speakers)).all(::said)
        }

        private fun said(word: String): Boolean = word in words ||
            if (CJK.containsMatchIn(word)) saidInCjk(word) else words.any { sameStem(it, word) }

        /** An inflection: "migrate" for "migration", "fatture" for "fattura". Numbers must match exactly. */
        private fun sameStem(heard: String, word: String): Boolean =
            word.none(Char::isDigit) &&
                heard.commonPrefixWith(word).length >= maxOf(MIN_STEM, maxOf(heard.length, word.length) - MAX_ENDING)

        /** No word boundaries in CJK: most neighbouring character pairs must occur in the transcript. */
        private fun saidInCjk(word: String): Boolean {
            val pairs = word.windowed(2)
            return pairs.isNotEmpty() && pairs.count { it in folded } * 2 >= pairs.size
        }
    }
}
