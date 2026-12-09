package io.codemyriad.cassini.engine.cohere

import io.codemyriad.cassini.core.Failure
import io.codemyriad.cassini.core.UserFacingException
import io.codemyriad.cassini.core.asr.CohereFinal
import io.codemyriad.cassini.core.asr.CohereFinalProfile
import io.codemyriad.cassini.core.asr.CohereSegmentKey
import io.codemyriad.cassini.core.asr.CohereSpan
import io.codemyriad.cassini.core.asr.CohereTrackContext
import io.codemyriad.cassini.core.asr.FileCohereRawCache
import io.codemyriad.cassini.core.asr.InMemoryCohereRawCache
import io.codemyriad.cassini.core.asr.OwnershipWindow
import io.codemyriad.cassini.core.asr.SampleRange
import io.codemyriad.cassini.core.format.RecordingDetails
import io.codemyriad.cassini.core.format.TimedWord
import io.codemyriad.cassini.core.format.Transcript
import io.codemyriad.cassini.core.format.Word
import io.codemyriad.cassini.core.format.WritingDownFacts
import io.codemyriad.cassini.core.models.SpeechModel
import io.codemyriad.cassini.engine.asr.NativeWordDecoder
import io.codemyriad.cassini.engine.job.Recognizer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * End-to-end offline tests for D-1352:
 * - Both profiles (`cohere-vad-final-v1` default vs `cohere-final-v1` selectable context)
 * - Accepted and rejected joins (never publishing a rejected candidate alongside its replacement)
 * - Gaps, presence holes, and source ownership boundaries
 * - Short and mixed-language abstentions (`und`) and Italian/English labeling
 * - Cold output authority across empty, partial, warm, and stale/corrupt raw caches (including forced rejection)
 * - Weight SHA-256 verification on Silero VAD
 * - Persistence of `recordingDetails.writingDown.recognitionProfile` without migrating existing transcripts
 */
class CohereFinalPipelineTest {
    @get:Rule val folder = TemporaryFolder()

    private val pcm = FloatArray(160_000) { idx -> ((idx % 97) - 48) / 100f }
    private val spanA = CohereSpan(0, 16_000, "silence")
    private val spanB = CohereSpan(24_000, 40_000, "silence")
    private val joinedAB = CohereSpan(0, 40_000, CohereFinal.REASON)

    private val italianA = listOf(
        Word("source", 0, 400, "Buongiorno"),
        Word("source", 400, 600, "a"),
        Word("source", 600, 950, "tutti."),
    )
    private val italianB = listOf(
        Word("source", 0, 300, "Oggi"),
        Word("source", 300, 700, "parliamo"),
        Word("source", 700, 950, "della"),
    )
    private val italianJoined = listOf(
        Word("source", 0, 400, "Buongiorno"),
        Word("source", 400, 600, "a"),
        Word("source", 600, 950, "tutti."),
        Word("source", 1500, 1800, "Oggi"),
        Word("source", 1800, 2200, "parliamo"),
        Word("source", 2200, 2450, "della"),
    )

    private fun slice(start: Long, end: Long): FloatArray = pcm.copyOfRange(start.toInt(), end.toInt())

    @Test
    fun defaultProfileKeepsOriginalSpansAndLabelsEmittedText() {
        val decodedLengths = mutableListOf<Int>()
        val result = CohereFinalPipeline.finalizeTrack(
            originalSpans = listOf(spanA, spanB),
            readSlice = ::slice,
            decodeRaw = { samples ->
                decodedLengths += samples.size
                when (samples.size) {
                    16_000 -> if (samples.contentEquals(slice(0, 16_000))) italianA else italianB
                    else -> error("Default profile must not join spans")
                }
            },
            profile = CohereFinalProfile.VAD_FINAL,
        )
        assertEquals(listOf(spanA, spanB), result.segments)
        assertEquals(listOf(16_000, 16_000), decodedLengths)
        assertEquals("it", result.transcript.language)
        assertEquals(
            listOf("Buongiorno", "a", "tutti.", "Oggi", "parliamo", "della"),
            result.transcript.words.map { it.text },
        )
        assertEquals(listOf(0L, 400L, 600L, 1500L, 1800L, 2200L), result.transcript.words.map { it.startMs })
    }

    @Test
    fun contextProfileAcceptsValidJoinAndDecodesOnce() {
        val decodedLengths = mutableListOf<Int>()
        val result = CohereFinalPipeline.finalizeTrack(
            originalSpans = listOf(spanA, spanB),
            readSlice = ::slice,
            decodeRaw = { samples ->
                decodedLengths += samples.size
                assertEquals(40_000, samples.size)
                italianJoined
            },
            profile = CohereFinalProfile.CONTEXT_FINAL,
        )
        assertEquals(listOf(joinedAB), result.segments)
        assertEquals(listOf(40_000), decodedLengths)
        assertEquals(0, result.rejectedJoins)
        assertEquals("it", result.transcript.language)
        assertEquals(italianJoined.map { it.text }, result.transcript.words.map { it.text })
    }

    @Test
    fun rejectedJoinNeverPublishesCandidateAlongsideReplacement() {
        // Candidate places a hallucinated word midpoint inside the covered gap [16000, 24000) -> [1000ms, 1500ms).
        val hallucinatedCandidate = listOf(
            Word("source", 0, 400, "HALLUCINATED_CANDIDATE"),
            Word("source", 1200, 1300, "GAP_INSERTION"),
        )
        val result = CohereFinalPipeline.finalizeTrack(
            originalSpans = listOf(spanA, spanB),
            readSlice = ::slice,
            decodeRaw = { samples ->
                when {
                    samples.size == 40_000 -> hallucinatedCandidate
                    samples.contentEquals(slice(0, 16_000)) -> italianA
                    else -> italianB
                }
            },
            profile = CohereFinalProfile.CONTEXT_FINAL,
        )
        assertEquals(1, result.rejectedJoins)
        assertEquals(listOf(spanA, spanB), result.segments)
        val texts = result.transcript.words.map { it.text }
        assertFalse(
            "Rejected candidate must never appear",
            texts.any { it.contains("HALLUCINATED") || it.contains("GAP") },
        )
        assertEquals(listOf("Buongiorno", "a", "tutti.", "Oggi", "parliamo", "della"), texts)
        assertEquals("it", result.transcript.language)
    }

    @Test
    fun gapsAndSourceBoundariesPreventMerging() {
        val farB = CohereSpan(40_001, 56_000, "silence")
        val gapResult = CohereFinalPipeline.finalizeTrack(
            originalSpans = listOf(spanA, farB),
            readSlice = ::slice,
            decodeRaw = { italianA },
            profile = CohereFinalProfile.CONTEXT_FINAL,
        )
        assertEquals(listOf(spanA, farB), gapResult.segments)

        val presenceHole = CohereFinalPipeline.finalizeTrack(
            originalSpans = listOf(spanA, spanB),
            readSlice = ::slice,
            decodeRaw = { italianA },
            profile = CohereFinalProfile.CONTEXT_FINAL,
            trackContext = CohereTrackContext(presence = listOf(SampleRange(0, 16_000), SampleRange(24_000, 40_000))),
        )
        assertEquals(listOf(spanA, spanB), presenceHole.segments)

        val ownershipHole = CohereFinalPipeline.finalizeTrack(
            originalSpans = listOf(spanA, spanB),
            readSlice = ::slice,
            decodeRaw = { italianA },
            profile = CohereFinalProfile.CONTEXT_FINAL,
            trackContext = CohereTrackContext(
                offsetMs = 1000.0,
                ownershipWindows = listOf(OwnershipWindow(1000.0, 2000.0), OwnershipWindow(2500.0, null)),
            ),
        )
        assertEquals(listOf(spanA, spanB), ownershipHole.segments)
    }

    @Test
    fun shortAndMixedLanguageAbstainWithUnd() {
        // Short (< 4 tokens): abstains.
        val shortResult = CohereFinalPipeline.finalizeTrack(
            originalSpans = listOf(spanA),
            readSlice = ::slice,
            decodeRaw = { listOf(Word("source", 0, 400, "Grazie"), Word("source", 400, 800, "mille")) },
            profile = CohereFinalProfile.VAD_FINAL,
        )
        assertEquals(Transcript.UNDETERMINED, shortResult.transcript.language)

        // Mixed Italian + English across blocks: abstains with "und".
        val italianBlock = List(32) { idx -> Word("source", idx * 10L, idx * 10L + 5L, "riunione") }
        val englishBlock = List(32) { idx -> Word("source", idx * 10L, idx * 10L + 5L, "meeting") }
        val mixedResult = CohereFinalPipeline.finalizeTrack(
            originalSpans = listOf(spanA, spanB),
            readSlice = ::slice,
            decodeRaw = { samples ->
                if (samples.contentEquals(slice(0, 16_000))) italianBlock else englishBlock
            },
            profile = CohereFinalProfile.VAD_FINAL,
        )
        assertEquals(Transcript.UNDETERMINED, mixedResult.transcript.language)
    }

    @Suppress("LongMethod") // Exercises cold, partial, warm, stale, and corrupt cache parity together.
    @Test
    fun identicalFinalsAcrossEmptyPartialWarmAndStaleCachesIncludingForcedRejection() {
        val modelId = SpeechModel.COHERE_NANO.identity
        val decode: (FloatArray) -> List<Word> = { samples ->
            when {
                samples.size == 40_000 -> listOf(Word("source", 1200, 1300, "REJECTED_GAP_WORD"))
                samples.contentEquals(slice(0, 16_000)) -> italianA
                else -> italianB
            }
        }

        // 1. Cold (empty cache): authoritative output.
        val cold = CohereFinalPipeline.finalizeTrack(
            originalSpans = listOf(spanA, spanB),
            readSlice = ::slice,
            decodeRaw = decode,
            profile = CohereFinalProfile.CONTEXT_FINAL,
            modelIdentity = modelId,
        )
        assertEquals(1, cold.rejectedJoins)
        assertEquals(0, cold.cacheHits)
        assertEquals(3, cold.decodedSegments)

        // 2. Partial cache (only spanA cached).
        val partialCache = InMemoryCohereRawCache().apply {
            val pcmA = slice(0, 16_000)
            put(modelId, CohereSegmentKey.pcmSha256(pcmA), pcmA.size, italianA)
        }
        val partial = CohereFinalPipeline.finalizeTrack(
            originalSpans = listOf(spanA, spanB),
            readSlice = ::slice,
            decodeRaw = decode,
            profile = CohereFinalProfile.CONTEXT_FINAL,
            modelIdentity = modelId,
            cache = partialCache,
        )
        assertEquals(cold.transcript, partial.transcript)
        assertEquals(cold.segments, partial.segments)
        assertEquals(1, partial.cacheHits)
        assertEquals(2, partial.decodedSegments)

        // 3. Warm cache (joined candidate + both original spans cached: zero neural decodes, still rejects candidate!).
        val warmCache = InMemoryCohereRawCache().apply {
            val pcmJ = slice(0, 40_000)
            val pcmA = slice(0, 16_000)
            val pcmB = slice(24_000, 40_000)
            put(modelId, CohereSegmentKey.pcmSha256(pcmJ), pcmJ.size, decode(pcmJ))
            put(modelId, CohereSegmentKey.pcmSha256(pcmA), pcmA.size, italianA)
            put(modelId, CohereSegmentKey.pcmSha256(pcmB), pcmB.size, italianB)
        }
        val warm = CohereFinalPipeline.finalizeTrack(
            originalSpans = listOf(spanA, spanB),
            readSlice = ::slice,
            decodeRaw = { error("Warm cache must not invoke decoder") },
            profile = CohereFinalProfile.CONTEXT_FINAL,
            modelIdentity = modelId,
            cache = warmCache,
        )
        assertEquals(cold.transcript, warm.transcript)
        assertEquals(cold.segments, warm.segments)
        assertEquals(3, warm.cacheHits)
        assertEquals(0, warm.decodedSegments)

        // 4. Stale/corrupt file cache (wrong model identity, then corrupt JSON): ignored, matches cold output.
        val cacheFile = folder.newFile("cohere-segments.json")
        FileCohereRawCache(cacheFile, "stale-model-id").save(
            mapOf(
                (CohereSegmentKey.pcmSha256(slice(0, 16_000)) to 16_000) to listOf(Word("source", 0, 100, "STALE")),
            ),
        )
        val stale = CohereFinalPipeline.finalizeTrack(
            originalSpans = listOf(spanA, spanB),
            readSlice = ::slice,
            decodeRaw = decode,
            profile = CohereFinalProfile.CONTEXT_FINAL,
            modelIdentity = modelId,
            cache = FileCohereRawCache(cacheFile, modelId),
        )
        assertEquals(cold.transcript, stale.transcript)
        assertEquals(0, stale.cacheHits)

        cacheFile.writeText("{corrupt json")
        val corrupt = CohereFinalPipeline.finalizeTrack(
            originalSpans = listOf(spanA, spanB),
            readSlice = ::slice,
            decodeRaw = decode,
            profile = CohereFinalProfile.CONTEXT_FINAL,
            modelIdentity = modelId,
            cache = FileCohereRawCache(cacheFile, modelId),
        )
        assertEquals(cold.transcript, corrupt.transcript)
        assertEquals(0, corrupt.cacheHits)
    }

    @Test
    fun sileroVadRejectsWrongWeightHash() {
        val badVad = folder.newFile("silero_vad.onnx").apply { writeText("not the pinned silero weights") }
        val error = assertThrows(UserFacingException::class.java) {
            SileroFrameVad(badVad.absolutePath)
        }
        assertEquals(Failure.MODEL, error.failure)
    }

    @Test
    fun recordingDetailsPersistsRecognitionProfileWithoutMigratingExistingTranscripts() {
        val manifest = JSONObject()
            .put("meeting", JSONObject().put("id", "mtg_11111111-1111-1111-1111-111111111111").put("title", "Test"))
            .put("speakers", org.json.JSONArray())

        // Null facts (non-Cohere or legacy) does not create x["codemyriad.io"].
        RecordingDetails.applyWritingDown(manifest, null)
        assertNull(manifest.optJSONObject("x"))
        assertNull(RecordingDetails.recognitionProfile(manifest))

        // Default Cohere profile writes schema-required writingDown facts + recognitionProfile.
        RecordingDetails.applyWritingDown(
            manifest,
            WritingDownFacts(
                wallDurationMs = 1234L,
                resumed = false,
                recognitionProfile = CohereFinalProfile.VAD_FINAL,
                diarizationRan = false,
                speakersFound = 0,
                diarizationFailed = false,
            ),
        )
        assertEquals(CohereFinal.DEFAULT, RecordingDetails.recognitionProfile(manifest))
        val wd = manifest.getJSONObject("x").getJSONObject("codemyriad.io")
            .getJSONObject("meeting").getJSONObject("recordingDetails").getJSONObject("writingDown")
        assertEquals(1234L, wd.getLong("wallDurationMs"))
        assertEquals(false, wd.getBoolean("resumed"))
        assertEquals("skipped", wd.getJSONObject("speakerSeparation").getString("status"))

        // Selectable context profile updates the field cleanly.
        RecordingDetails.applyWritingDown(
            manifest,
            WritingDownFacts(
                wallDurationMs = 2345L,
                resumed = true,
                recognitionProfile = CohereFinalProfile.CONTEXT_FINAL,
                diarizationRan = true,
                speakersFound = 2,
                diarizationFailed = false,
            ),
        )
        assertEquals(CohereFinal.PROFILE, RecordingDetails.recognitionProfile(manifest))
        val updated = manifest.getJSONObject("x").getJSONObject("codemyriad.io")
            .getJSONObject("meeting").getJSONObject("recordingDetails").getJSONObject("writingDown")
        assertEquals(2345L, updated.getLong("wallDurationMs"))
        assertEquals(true, updated.getBoolean("resumed"))
        assertEquals("completed", updated.getJSONObject("speakerSeparation").getString("status"))
        assertEquals(2, updated.getJSONObject("speakerSeparation").getInt("speakersFound"))
    }

    @Test
    fun finalCheckpointResumePreservesWordsAndLanguageAtEof() {
        val audio = FloatArray(16_000 * 3) { 0.1f }
        val decodeCalls = AtomicInteger(0)
        val first = CohereFinalRecognizer(
            openDecoder = {
                decodeCalls.incrementAndGet()
                fakeDecoder(italianA + italianB)
            },
            openVad = { constantVad(1.0f) },
            profile = CohereFinalProfile.VAD_FINAL,
            callbacks = Recognizer.Callbacks(
                onChunk = { _, _, words -> words },
                onStage = { _, _, _ -> },
                onProgress = {},
            ),
            pcmScratch = folder.newFile("cohere-eof-1.f32"),
        )
        val initialTranscript = first.use { rec ->
            rec.accept(audio, audio.size)
            rec.finish(3_000L)
        }
        val savedCheckpoint = first.checkpoint()
        assertEquals(1, decodeCalls.get())
        assertEquals("it", initialTranscript.language)
        assertTrue(initialTranscript.words.isNotEmpty())
        assertTrue(savedCheckpoint.cohere?.finished == true)
        assertEquals("it", savedCheckpoint.cohere?.language)

        // Resuming at EOF after final checkpoint must not re-decode or overwrite with an empty transcript.
        val resumed = CohereFinalRecognizer(
            openDecoder = { error("Finished Cohere checkpoint must not re-decode") },
            openVad = { error("Finished Cohere checkpoint must not re-run VAD") },
            profile = CohereFinalProfile.VAD_FINAL,
            callbacks = Recognizer.Callbacks(
                onChunk = { _, _, words -> words },
                onStage = { _, _, _ -> },
                onProgress = {},
            ),
            pcmScratch = folder.newFile("cohere-eof-2.f32"),
            restored = savedCheckpoint,
        )
        val resumedTranscript = resumed.use { rec -> rec.finish(3_000L) }
        assertEquals(initialTranscript, resumedTranscript)
        assertEquals("it", resumed.language)
    }

    @Suppress("LongMethod") // Event-gated stop + resume across two Cohere finalization groups.
    @Test
    fun midFinalizationStopCheckpointsAndResumesWithoutRedecodingCompletedGroups() {
        // Two speech regions separated by 2.0 s silence (> 1.5 s join gap) -> 2 independent groups.
        val totalSamples = 16_000 * 6
        val audio = FloatArray(totalSamples) { idx ->
            if (idx < 16_000 || idx >= 16_000 * 4) 0.2f else 0.0f
        }
        val vad: () -> FrameProbabilityVad = {
            var frame = 0
            object : FrameProbabilityVad {
                override fun probability(frame512: FloatArray): Float {
                    val sample = frame * 512
                    frame++
                    return if (sample < 16_000 || (sample >= 16_000 * 4 && sample < 16_000 * 5)) 0.95f else 0.01f
                }

                override fun reset() = Unit

                override fun close() = Unit
            }
        }
        val decodeIndex = AtomicInteger(0)
        val groupWords = listOf(italianA, italianB)
        val stopNow = AtomicBoolean(false)
        val firstGroupCheckpointed = CountDownLatch(1)
        var savedState: io.codemyriad.cassini.core.checkpoint.RecognitionState? = null

        class PausedSignal : RuntimeException()

        var firstRef: CohereFinalRecognizer? = null
        val first = CohereFinalRecognizer(
            openDecoder = {
                object : NativeWordDecoder {
                    override fun decode(
                        audio: io.codemyriad.cassini.core.audio.PcmAudio,
                        start: Int,
                        length: Int,
                        headPad: Int,
                        tailPad: Int,
                    ): List<TimedWord> {
                        val idx = decodeIndex.getAndIncrement()
                        return groupWords[idx].map { TimedWord(it, 0) }
                    }

                    override fun close() = Unit
                }
            },
            openVad = vad,
            profile = CohereFinalProfile.VAD_FINAL,
            callbacks = Recognizer.Callbacks(
                checkReplayActive = {
                    if (stopNow.get()) throw PausedSignal()
                },
                onChunk = { _, _, words -> words },
                onStage = { _, _, _ -> },
                onProgress = {},
                onCheckpoint = {
                    savedState = firstRef?.checkpoint()
                    stopNow.set(true)
                    firstGroupCheckpointed.countDown()
                },
            ),
            pcmScratch = folder.newFile("cohere-stop-1.f32"),
        )
        firstRef = first

        var paused = false
        first.use { rec ->
            rec.accept(audio, audio.size)
            try {
                rec.finish(6_000L)
            } catch (_: PausedSignal) {
                paused = true
            }
        }
        assertTrue("Expected stop after first finalized group", paused)
        assertTrue(firstGroupCheckpointed.await(2, TimeUnit.SECONDS))
        assertEquals("Decoder must stop before second group", 1, decodeIndex.get())
        val checkpoint = checkNotNull(savedState)
        assertEquals(1, checkpoint.cohere?.completedGroups)
        assertEquals(false, checkpoint.cohere?.finished)

        // Resume from checkpoint: group 0 is skipped, only group 1 is decoded, and final result matches full run.
        val resumedDecodes = AtomicInteger(0)
        val resumed = CohereFinalRecognizer(
            openDecoder = {
                object : NativeWordDecoder {
                    override fun decode(
                        audio: io.codemyriad.cassini.core.audio.PcmAudio,
                        start: Int,
                        length: Int,
                        headPad: Int,
                        tailPad: Int,
                    ): List<TimedWord> {
                        resumedDecodes.incrementAndGet()
                        return italianB.map { TimedWord(it, 0) }
                    }

                    override fun close() = Unit
                }
            },
            openVad = vad,
            profile = CohereFinalProfile.VAD_FINAL,
            callbacks = Recognizer.Callbacks(
                onChunk = { _, _, words -> words },
                onStage = { _, _, _ -> },
                onProgress = {},
            ),
            pcmScratch = folder.newFile("cohere-stop-2.f32"),
            restored = checkpoint,
            replay = { limit, sink -> sink(audio, limit.toInt()) },
        )
        val resumedTranscript = resumed.use { rec -> rec.finish(6_000L) }
        assertEquals("Resume must decode only remaining group", 1, resumedDecodes.get())
        assertEquals("it", resumedTranscript.language)
        assertEquals(italianA.size + italianB.size, resumedTranscript.words.size)
    }

    private fun fakeDecoder(words: List<Word>): NativeWordDecoder = object : NativeWordDecoder {
        override fun decode(
            audio: io.codemyriad.cassini.core.audio.PcmAudio,
            start: Int,
            length: Int,
            headPad: Int,
            tailPad: Int,
        ): List<TimedWord> = words.map { TimedWord(it, 0) }

        override fun close() = Unit
    }

    private fun constantVad(prob: Float): FrameProbabilityVad = object : FrameProbabilityVad {
        override fun probability(frame512: FloatArray): Float = prob

        override fun reset() = Unit

        override fun close() = Unit
    }
}
