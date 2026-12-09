package io.codemyriad.cassini.core.asr

import io.codemyriad.cassini.core.asr.whistle.WhistleSpeechGate
import io.codemyriad.cassini.core.asr.whistle.WhistleSpeechSegment
import io.codemyriad.cassini.core.checkpoint.WhistleSegmentCache
import io.codemyriad.cassini.core.format.QuotePairing
import io.codemyriad.cassini.core.format.Transcript
import io.codemyriad.cassini.core.format.Word
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * Runs the Android pipeline stages against every applicable case of the cross-app transcription parity vectors
 * (cassini-ux `contract/TRANSCRIPTION-PARITY.md`, `vectors/transcription-parity/`, D-1353), vendored in
 * `third_party/cassini-ux` (D-1357). Pure policy: no model, no device, no wall clock.
 *
 * Not run here, by design: `silentTrackD56Cases` (a phone note has one physical track and no D56 exclusion yet) and
 * `divergenceTraceCases` (they pin the cassini-ux `diff_stages` tool, not app output). `docs/transcription-parity.md`
 * records both.
 */
class TranscriptionParityVectorTest {
    private val vendor = File(System.getProperty("cassini.uxVendor", "../third_party/cassini-ux")!!)
    private val dir = File(vendor, "vectors/transcription-parity")

    private fun vectors(name: String) = JSONObject(File(dir, name).readText())

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun vendoredVectorsMatchTheirSha256Sums() {
        val lines = File(dir, "SHA256SUMS").readLines().filter { it.isNotBlank() }
        assertEquals(8, lines.size)
        for (line in lines) {
            val (digest, name) = line.split("  ", limit = 2)
            assertEquals("SHA256SUMS: $name", digest, sha256(File(dir, name).readBytes()))
        }
    }

    // Stage 2.3: SpeechGate --------------------------------------------------------------------------------------

    @Test
    fun speechGateMatchesEveryStateMachineCase() {
        val cases = vectors("vad-and-silence-vectors.json").getJSONArray("speechGateCases")
        assertEquals(6, cases.length())
        for (case in cases.objects()) {
            val id = case.getString("id")
            assertEquals("$id: Android's gate is fixed at 15 s", 15, case.getInt("maxSeconds"))
            val probabilities = case.getJSONArray("probRuns").objects().flatMap { run ->
                List(run.getInt("count")) { run.getDouble("prob").toFloat() }
            }
            val segments = ArrayList<WhistleSpeechSegment>()
            var frame = 0
            val gate = WhistleSpeechGate({ probabilities[frame++] }, { segments += it })
            gate.accept(FloatArray(probabilities.size * FRAME + case.getInt("tailSamples")))
            gate.finish()
            assertEquals("$id: every frame scored once", probabilities.size, frame)
            val expected = case.getJSONArray("expected").objects().map {
                WhistleSpeechSegment(it.getLong("startSample"), it.getLong("endSample"), it.getString("reason"))
            }
            assertEquals(id, expected, segments)
        }
    }

    // Stage 3a / 4: Whistle placement and cold-versus-warm equivalence -------------------------------------------

    @Test
    fun whistlePlacementMatchesColdAndWarmItems() {
        val root = vectors("whistle-policy-vectors.json")
        val cases = root.getJSONArray("cases")
        assertEquals(8, cases.length())
        for (case in cases.objects()) {
            val id = case.getString("id")
            val segments = case.getJSONArray("segments").objects()
            fun place(raw: (JSONObject) -> JSONArray) = segments.flatMap { segment ->
                val span = CohereSpan(segment.getLong("startSample"), segment.getLong("endSample"))
                val placed = TrackPlacement.placeWords(
                    relativeWords(raw(segment)),
                    span,
                    span.sampleCount,
                    case.getDouble("offsetMs"),
                    case.optLongOrNull("audioEndMs"),
                    case.getString("speaker"),
                )
                TrackPlacement.keepWords(placed, presence(case), case.getDouble("offsetMs"), ownership(case))
            }
            val cold = place { it.getJSONArray("coldRelativeWords") }
            assertEquals("$id: cold items", items(case.getJSONArray("expectedColdItems")), cold)
            // A raw cache hit replaces inference only (section 5.3): the same raw words give the same saved items.
            val expected = case.getJSONObject("expected")
            assertEquals("$id: warm equals cold", cold, items(expected.getJSONArray("items")))
            if (expected.getInt("cacheHits") > 0) {
                val entries = case.getJSONObject("rawCache").getJSONObject("segments")
                val model = case.getString("modelIdentity")
                val hits = segments.filter { entries.has(cacheKey(model, it)) }
                assertEquals("$id: cached segments", expected.getInt("cacheHits"), hits.size)
                val warm = place { segment ->
                    if (segment in hits) {
                        entries.getJSONObject(cacheKey(model, segment)).getJSONArray("relativeWords")
                    } else {
                        segment.getJSONArray("coldRelativeWords")
                    }
                }
                assertEquals("$id: warm items", cold, warm)
            }
        }
    }

    @Test
    fun whistleSegmentCacheRejectsTheMalformedWordEntries() {
        // Android keeps its own work-directory cache format (cassini.whistle-segment-cache.v1, seconds-valued words),
        // so the v2 envelope fields have no Android counterpart; the word-level malformations must still miss.
        val androidVerdicts = mapOf(
            "whistle-cold-vs-warm-partial-cache" to true,
            "whistle-malformed-cache-empty-word-object" to false,
            "whistle-malformed-cache-invalid-timing-types" to false,
        )
        val cases = vectors("whistle-policy-vectors.json").getJSONArray("cases").objects()
            .associateBy { it.getString("id") }
        for ((id, valid) in androidVerdicts) {
            val words = cachedRelativeWords(checkNotNull(cases[id]))
            val android = JSONArray()
            for (word in words.objects()) {
                android.put(
                    JSONObject()
                        .putOpt("word", word.opt("text"))
                        .putOpt("start", seconds(word.opt("startMs")))
                        .putOpt("end", seconds(word.opt("endMs"))),
                )
            }
            val json = JSONObject().put("words", android).toString().toByteArray()
            assertEquals(id, valid, WhistleSegmentCache.isValidSegmentJson(json))
        }
    }

    // Stage 3b: Parakeet Ultra ----------------------------------------------------------------------------------

    @Test
    fun parakeetTokensAssembleAndPlaceLikeD16() {
        val cases = vectors("parakeet-policy-vectors.json").getJSONArray("tokenAssemblyCases")
        assertEquals(2, cases.length())
        for (case in cases.objects()) {
            val id = case.getString("id")
            val tokens = case.getJSONArray("tokens").objects()
            val words = TokenWords.timedWordsFromTokens(
                tokens.map { it.getString("token") }.toTypedArray(),
                FloatArray(tokens.size) { tokens[it].getDouble("ts").toFloat() },
                FloatArray(tokens.size) { tokens[it].getDouble("dur").toFloat() },
            )
            // The Parakeet path: decoder words onto the recording clock, then clipped at the recording end.
            val baseMs = TrackPlacement.wordMs(case.getDouble("offsetMs"), case.getLong("segmentStartSample"))
            val placed = WordGate.clampWordsToTimelineEnd(
                WordGate.offsetDecoderWords(words, baseMs, 0L),
                case.getLong("audioEndMs"),
                0L,
            ).map { it.word.copy(speaker = case.getString("speaker")) }
            assertEquals(id, items(case.getJSONArray("expected")), placed)
        }
    }

    @Test
    fun parakeetWindowSeamsDeduplicateOnlyTemporallyAlignedCopies() {
        val cases = vectors("parakeet-policy-vectors.json").getJSONArray("windowOverlapCases")
        assertEquals(3, cases.length())
        for (case in cases.objects()) {
            val id = case.getString("id")
            var merged = emptyList<Word>()
            case.getJSONArray("windows").objects().forEachIndexed { index, window ->
                val overlapStart = window.getLong("overlapStartMs")
                val overlapMs = window.getLong("overlapEndMs") - overlapStart
                val words = items(window.getJSONArray("words"))
                merged = SeamMerge.merge(merged, words, index == 0, overlapStart, overlapMs)
            }
            assertEquals(id, items(case.getJSONArray("expected")), merged)
        }
    }

    // Stage 3c: Cohere Transcribe 2 Nano ------------------------------------------------------------------------

    @Test
    fun cohereProfileSelectionFallsBackToTheVadDefault() {
        val cases = vectors("cohere-policy-vectors.json").getJSONArray("profileSelectionCases")
        assertEquals(4, cases.length())
        for (case in cases.objects()) {
            val raw = if (case.isNull("rawProfile")) null else case.getString("rawProfile")
            assertEquals(case.getString("id"), case.getString("expected"), CohereFinalProfile.select(raw).id)
        }
    }

    @Test
    fun cohereCandidateRepetitionAndRateCases() {
        val cases = vectors("cohere-policy-vectors.json").getJSONArray("repetitionAndRateCases")
        assertEquals(8, cases.length())
        for (case in cases.objects()) {
            val parts = case.getJSONArray("parts").objects().map {
                CohereSpan(it.getLong("startSample"), it.getLong("endSample"))
            }
            val words = case.getJSONArray("words").objects().map {
                Word("source", it.getLong("startMs"), it.getLong("endMs"), it.getString("text"))
            }
            val accepted = CohereFinal.accept(words, parts, case.getDouble("offsetMs"))
            assertEquals(case.getString("id"), case.getBoolean("expectedAccept"), accepted)
        }
    }

    @Test
    fun cohereExtraGroupCases() {
        val cases = vectors("cohere-policy-vectors.json").getJSONArray("extraGroupCases")
        assertEquals(1, cases.length())
        for (case in cases.objects()) {
            val spans = case.getJSONArray("spans").pairs().map { (start, end) -> CohereSpan(start, end) }
            val physical = case.getJSONObject("track").getJSONArray("spans").objects()
            val context = CohereTrackContext(
                offsetMs = case.getDouble("offsetMs"),
                presence = presence(case),
                multiFile = physical.size > 1,
                physicalSpanHasOwnership = physical.any { it.optJSONArray("ownershipWindows") != null },
            )
            val lengths = ints(case.getJSONArray("expectedLengths"))
            assertEquals(case.getString("id"), lengths, CohereFinal.groups(spans, context).map { it.size })
        }
    }

    // Stage 5: offline lid.176.ftz labeling ---------------------------------------------------------------------

    @Test
    fun languageTokensAndBlocksMatch() {
        val cases = vectors("formatting-and-language-vectors.json").getJSONArray("lidTokenizationCases")
        assertEquals(4, cases.length())
        for (case in cases.objects()) {
            val id = case.getString("id")
            val texts = case.getJSONArray("words").objects().map { it.getString("text") }
            val tokens = texts.flatMap(CohereLanguage::tokens)
            assertEquals("$id: tokens", strings(case.getJSONArray("expectedTokens")), tokens)
            val blocks = ArrayList<Int>()
            val recorder = CohereLanguage.BlockLabeler { block ->
                blocks += block.size
                null
            }
            val evidence = CohereLanguage.Evidence { recorder }
            evidence.addWords(0, texts.map { Word("source", 0, 0, it) })
            assertEquals("$id: abstains", Transcript.UNDETERMINED, evidence.finish())
            val expected = ints(case.getJSONArray("expectedBlockLengths"))
            assertEquals("$id: scored blocks", expected, blocks)
        }
    }

    @Test
    fun languageAggregationAbstainsAndDegradesToUnd() {
        val root = vectors("formatting-and-language-vectors.json")
        assertEquals(CohereLanguage.PIN, root.getString("lidAssetSha256"))
        val resource = CohereLanguage::class.java.getResourceAsStream(CohereLanguage.RESOURCE_PATH)
        val bundled = checkNotNull(resource).use { it.readBytes() }
        val corrupt = bundled.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        val cases = root.getJSONArray("lidAggregationCases")
        assertEquals(5, cases.length())
        for (case in cases.objects()) {
            val id = case.getString("id")
            val tracks = case.getJSONArray("trackBlockPredictions").let { array ->
                List(array.length()) { array.getJSONArray(it).objects() }
            }
            // Each block's first token names its track and block, so the labeler answers with that block's
            // prediction.
            val predictions = tracks.flatMapIndexed { t, blocks ->
                blocks.mapIndexed { b, p -> "t${t}b$b" to p }
            }.toMap()
            val scripted = CohereLanguage.BlockLabeler { block ->
                val prediction = checkNotNull(predictions[block.first()])
                val confident = prediction.getDouble("probability") >= CohereLanguage.THRESHOLD
                prediction.optString("label").takeIf { confident }
            }
            val provider: () -> CohereLanguage.BlockLabeler? = when {
                !case.getBoolean("assetAvailable") -> { -> null }
                case.getString("assetSha256") != CohereLanguage.PIN -> { ->
                    // The real loader path: a byte-changed asset fails the SHA-256 pin and labels nothing.
                    runCatching { CohereLanguage.Classifier.fromBytes(corrupt) }.getOrNull()
                }
                else -> { -> scripted }
            }
            val evidence = CohereLanguage.Evidence(provider)
            tracks.forEachIndexed { t, blocks ->
                val words = blocks.indices.flatMap { b ->
                    List(CohereLanguage.BLOCK) { i -> if (i == 0) "t${t}b$b" else "w$i" }
                }
                evidence.addTexts(t, words)
            }
            assertEquals(id, case.getString("expectedLabel"), evidence.finish())
        }
    }

    // Stage 6: D47 quotes and turns -----------------------------------------------------------------------------

    @Test
    fun quotePairingMatchesD47AndTurnGrouping() {
        val cases = vectors("formatting-and-language-vectors.json").getJSONArray("quoteNormalizationCases")
        assertEquals(2, cases.length())
        for (case in cases.objects()) {
            val id = case.getString("id")
            val normalized = QuotePairing.apply(items(case.getJSONArray("items")))
            assertEquals("$id: items", items(case.getJSONArray("expectedItems")), normalized)
            val turns = ArrayList<JSONObject>()
            for (word in normalized) {
                val last = turns.lastOrNull()
                if (last != null && last.getString("speaker") == word.speaker) {
                    last.put("endMs", maxOf(last.getLong("endMs"), word.endMs))
                    last.put("wordCount", last.getInt("wordCount") + 1)
                    last.put("text", last.getString("text") + " " + word.text)
                } else {
                    turns += JSONObject()
                        .put("speaker", word.speaker)
                        .put("startMs", word.startMs)
                        .put("endMs", word.endMs)
                        .put("wordCount", 1)
                        .put("text", word.text)
                }
            }
            val expectedTurns = case.getJSONArray("expectedTurns").objects().map { it.toString() }
            assertEquals("$id: turns", expectedTurns, turns.map { it.toString() })
        }
    }

    // -----------------------------------------------------------------------------------------------------------

    private fun relativeWords(array: JSONArray) = array.objects().map {
        Word("", it.getLong("startMs"), it.getLong("endMs"), it.getString("text"))
    }

    private fun items(array: JSONArray) = array.objects().map {
        Word(it.getString("speaker"), it.getLong("startMs"), it.getLong("endMs"), it.getString("text"))
    }

    private fun strings(array: JSONArray) = List(array.length()) { array.getString(it) }

    /** The words of the case's single raw cache entry. */
    private fun cachedRelativeWords(case: JSONObject): JSONArray {
        val segments = case.getJSONObject("rawCache").getJSONObject("segments")
        return segments.getJSONObject(segments.keys().next()).getJSONArray("relativeWords")
    }

    /** `HEAD-START-TRANSCRIPTION.md` section 4.2 key of [segment]'s raw result. */
    private fun cacheKey(model: String, segment: JSONObject): String {
        val count = segment.getLong("endSample") - segment.getLong("startSample")
        val preimage = "cassini.recognition-cache.v2\n$model\n${segment.getString("pcmF32Sha256")}\n$count"
        return sha256(preimage.toByteArray())
    }

    private fun presence(case: JSONObject): List<SampleRange>? =
        case.optJSONArray("presence")?.pairs()?.map { (start, end) -> SampleRange(start, end) }

    private fun ownership(case: JSONObject): List<OwnershipWindow>? =
        case.optJSONArray("ownershipWindows")?.let { array ->
            List(array.length()) {
                val pair = array.getJSONArray(it)
                OwnershipWindow(pair.getDouble(0), if (pair.isNull(1)) null else pair.getDouble(1))
            }
        }

    private fun ints(array: JSONArray) = List(array.length()) { array.getInt(it) }

    private fun JSONArray.pairs(): List<Pair<Long, Long>> = List(length()) {
        getJSONArray(it).getLong(0) to getJSONArray(it).getLong(1)
    }

    /** A millisecond number in seconds, as Android's segment JSON stores it; anything else passes through. */
    private fun seconds(value: Any?): Any? = (value as? Number)?.let { it.toDouble() / MS } ?: value

    private fun JSONObject.optLongOrNull(name: String): Long? =
        if (has(name) && !isNull(name)) getLong(name) else null

    private fun JSONArray.objects(): List<JSONObject> = List(length()) { getJSONObject(it) }

    private companion object {
        const val FRAME = 512
        const val MS = 1000.0
    }
}
