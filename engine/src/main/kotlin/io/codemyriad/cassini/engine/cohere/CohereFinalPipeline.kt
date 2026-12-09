package io.codemyriad.cassini.engine.cohere

import io.codemyriad.cassini.core.asr.CohereFinal
import io.codemyriad.cassini.core.asr.CohereFinalProfile
import io.codemyriad.cassini.core.asr.CohereLanguage
import io.codemyriad.cassini.core.asr.CohereRawCache
import io.codemyriad.cassini.core.asr.CohereSegmentKey
import io.codemyriad.cassini.core.asr.CohereSpan
import io.codemyriad.cassini.core.asr.CohereTrackContext
import io.codemyriad.cassini.core.asr.SileroInputFilter
import io.codemyriad.cassini.core.asr.TrackPlacement
import io.codemyriad.cassini.core.asr.whistle.WhistleSpeechGate
import io.codemyriad.cassini.core.format.Transcript
import io.codemyriad.cassini.core.format.Word
import io.codemyriad.cassini.core.models.SpeechModel
import io.codemyriad.cassini.engine.job.RecognitionCheckpointMismatch

/** Result of finalizing one track through [CohereFinalPipeline]. */
data class CohereFinalResult(
    val transcript: Transcript,
    val segments: List<CohereSpan>,
    val rejectedJoins: Int,
    val cacheHits: Int,
    val decodedSegments: Int,
)

/**
 * Portable Cohere final transcription pipeline (`docs/cohere-final.md`, D-1352).
 *
 * Implements both `cohere-vad-final-v1` (default) and `cohere-final-v1` (selective context joining) with exact
 * GNOME parity: Silero VAD v6.3 with 100 Hz Butterworth high-pass (VAD-only), desktop SpeechGate spans,
 * raw PCM-keyed cache reuse (replacing inference only), exact placement/clamping/presence filtering, candidate
 * acceptance/rejection (never publishing a rejected hypothesis), and offline `lid.176.ftz` final-text labeling.
 */
object CohereFinalPipeline {
    /**
     * Collects original SpeechGate spans on canonical 16 kHz [samples] without modifying [samples].
     * Resets [vad] before scanning so track boundaries never leak recurrent state.
     */
    fun detectSpans(samples: FloatArray, vad: FrameProbabilityVad): List<CohereSpan> {
        vad.reset()
        val filter = SileroInputFilter()
        val spans = ArrayList<CohereSpan>()
        val gate = WhistleSpeechGate(
            probability = { frame -> vad.probability(filter.process(frame)) },
            onSegment = { seg -> spans += CohereSpan(seg.startSample, seg.endSample, seg.reason) },
        )
        gate.accept(samples, samples.size)
        gate.finish()
        return spans
    }

    /**
     * Finalizes one track from canonical 16 kHz PCM [samples] and its detected [originalSpans].
     *
     * [readSlice] reads `[startSample, endSample)` of the exact unmodified 16 kHz float32 PCM.
     * [decodeRaw] runs `transcribe.cpp` (`VERBATIM`, word timestamps, `language = null`, zero padding = 0)
     * and returns segment-relative words.
     */
    @Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod")
    fun finalizeTrack(
        originalSpans: List<CohereSpan>,
        readSlice: (startSample: Long, endSample: Long) -> FloatArray,
        decodeRaw: (FloatArray) -> List<Word>,
        profile: CohereFinalProfile = CohereFinalProfile.DEFAULT,
        modelIdentity: String = SpeechModel.COHERE_NANO.identity,
        trackContext: CohereTrackContext = CohereTrackContext(),
        cache: CohereRawCache = CohereRawCache.Empty,
        speaker: String = "source",
        audioEndMs: Long? = null,
        languageProvider: () -> CohereLanguage.Classifier? = CohereLanguage::defaultClassifier,
        onSegment: (span: CohereSpan, pcm: FloatArray, words: List<Word>) -> List<Word> = { _, _, words -> words },
        skipGroups: Int = 0,
        initialWords: List<Word> = emptyList(),
        checkActive: () -> Unit = {},
        onGroupComplete: (completedGroups: Int, allWords: List<Word>, language: String) -> Unit = { _, _, _ -> },
    ): CohereFinalResult {
        val plannedGroups = when (profile) {
            CohereFinalProfile.VAD_FINAL -> originalSpans.map { listOf(it) }
            CohereFinalProfile.CONTEXT_FINAL -> CohereFinal.groups(originalSpans, trackContext)
        }
        if (skipGroups !in 0..plannedGroups.size) {
            throw RecognitionCheckpointMismatch("Invalid skipGroups=$skipGroups for ${plannedGroups.size}")
        }
        val evidence = CohereLanguage.Evidence(languageProvider)
        val allWords = ArrayList<Word>(initialWords)
        if (initialWords.isNotEmpty()) evidence.addWords(0, initialWords)
        val emittedSegments = ArrayList<CohereSpan>()
        var rejectedJoins = 0
        var cacheHits = 0
        var decodedSegments = 0

        fun recognisePcm(span: CohereSpan, pcm: FloatArray): Pair<FloatArray, List<Word>> {
            val pcmHash = CohereSegmentKey.pcmSha256(pcm)
            val cached = cache.get(modelIdentity, pcmHash, pcm.size)
            val rawWords = if (cached != null) {
                cacheHits++
                cached
            } else {
                decodedSegments++
                decodeRaw(pcm).also { cache.put(modelIdentity, pcmHash, pcm.size, it) }
            }
            val placed = TrackPlacement.placeWords(
                rawWords = rawWords,
                span = span,
                sampleCount = pcm.size.toLong(),
                offsetMs = trackContext.offsetMs,
                audioEndMs = audioEndMs,
                speaker = speaker,
            )
            val present = TrackPlacement.keepWords(
                placed,
                trackContext.presence,
                trackContext.offsetMs,
                trackContext.ownershipWindows,
            )
            return pcm to present
        }

        fun recognise(span: CohereSpan): Pair<FloatArray, List<Word>> =
            recognisePcm(span, readSlice(span.startSample, span.endSample))

        fun emit(span: CohereSpan, pcm: FloatArray, words: List<Word>) {
            val published = onSegment(span, pcm, words)
            emittedSegments += span
            allWords += published
            evidence.addWords(0, published)
        }

        fun emitOriginalParts(joinedSpan: CohereSpan, joinedPcm: FloatArray, parts: List<CohereSpan>) {
            rejectedJoins++
            for (part in parts) {
                val partStart = (part.startSample - joinedSpan.startSample).toInt()
                val partEnd = (part.endSample - joinedSpan.startSample).toInt()
                val (partPcm, present) = recognisePcm(part, joinedPcm.copyOfRange(partStart, partEnd))
                emit(part, partPcm, present)
            }
        }

        for (index in skipGroups until plannedGroups.size) {
            checkActive()
            val parts = plannedGroups[index]
            if (parts.size == 1) {
                val span = parts[0]
                val (pcm, words) = recognise(span)
                emit(span, pcm, words)
            } else {
                val joinedSpan = CohereSpan(parts.first().startSample, parts.last().endSample, CohereFinal.REASON)
                val (pcm, candidateWords) = recognise(joinedSpan)
                if (CohereFinal.accept(candidateWords, parts, trackContext.offsetMs)) {
                    emit(joinedSpan, pcm, candidateWords)
                } else {
                    // Never publish a rejected candidate; emit only the original component spans.
                    emitOriginalParts(joinedSpan, pcm, parts)
                }
            }
            onGroupComplete(index + 1, allWords.toList(), evidence.snapshot())
            checkActive()
        }

        val finalLanguage = evidence.finish()
        return CohereFinalResult(
            transcript = Transcript(allWords, finalLanguage),
            segments = emittedSegments,
            rejectedJoins = rejectedJoins,
            cacheHits = cacheHits,
            decodedSegments = decodedSegments,
        )
    }

    /** Convenience entry point for an in-memory canonical 16 kHz track. */
    @Suppress("LongParameterList")
    fun run(
        samples: FloatArray,
        vad: FrameProbabilityVad,
        decodeRaw: (FloatArray) -> List<Word>,
        profile: CohereFinalProfile = CohereFinalProfile.DEFAULT,
        modelIdentity: String = SpeechModel.COHERE_NANO.identity,
        trackContext: CohereTrackContext = CohereTrackContext(),
        cache: CohereRawCache = CohereRawCache.Empty,
        speaker: String = "source",
        audioEndMs: Long? = null,
        languageProvider: () -> CohereLanguage.Classifier? = CohereLanguage::defaultClassifier,
    ): CohereFinalResult {
        val spans = detectSpans(samples, vad)
        return finalizeTrack(
            originalSpans = spans,
            readSlice = { start, end -> samples.copyOfRange(start.toInt(), end.toInt()) },
            decodeRaw = decodeRaw,
            profile = profile,
            modelIdentity = modelIdentity,
            trackContext = trackContext,
            cache = cache,
            speaker = speaker,
            audioEndMs = audioEndMs,
            languageProvider = languageProvider,
        )
    }
}
