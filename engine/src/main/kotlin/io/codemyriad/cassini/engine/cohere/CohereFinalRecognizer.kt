package io.codemyriad.cassini.engine.cohere

import io.codemyriad.cassini.core.Failure
import io.codemyriad.cassini.core.asr.CohereFinal
import io.codemyriad.cassini.core.asr.CohereFinalProfile
import io.codemyriad.cassini.core.asr.CohereLanguage
import io.codemyriad.cassini.core.asr.CohereRawCache
import io.codemyriad.cassini.core.asr.CohereSpan
import io.codemyriad.cassini.core.asr.IncrementalState
import io.codemyriad.cassini.core.asr.SileroInputFilter
import io.codemyriad.cassini.core.asr.TrackPlacement
import io.codemyriad.cassini.core.asr.whistle.WhistleSpeechGate
import io.codemyriad.cassini.core.audio.PcmAudio
import io.codemyriad.cassini.core.audio.PcmFile
import io.codemyriad.cassini.core.checkpoint.CohereResume
import io.codemyriad.cassini.core.checkpoint.RecognitionState
import io.codemyriad.cassini.core.format.Transcript
import io.codemyriad.cassini.core.format.Word
import io.codemyriad.cassini.core.models.SpeechModel
import io.codemyriad.cassini.core.requireUser
import io.codemyriad.cassini.engine.asr.NativeWordDecoder
import io.codemyriad.cassini.engine.asr.Parakeet
import io.codemyriad.cassini.engine.job.RecognitionCheckpointMismatch
import io.codemyriad.cassini.engine.job.Recognizer
import java.io.File

/**
 * [Recognizer] adapter for Cohere Transcribe 2 Nano following GNOME's approved final transcription contract
 * (`docs/cohere-final.md`, D-1352).
 *
 * Streams canonical 16 kHz PCM into a temporary [PcmFile] while running Silero VAD v6.3 + desktop SpeechGate
 * (100 Hz Butterworth high-pass on VAD input only). On [finish], executes [CohereFinalPipeline] for the selected
 * [profile] (`cohere-vad-final-v1` or `cohere-final-v1`), reusing verified raw PCM-keyed cache entries if present,
 * passing each emitted segment to [callbacks.onChunk] for speaker attribution, and labeling the emitted text offline
 * with `lid.176.ftz`.
 */
@Suppress("LongParameterList")
class CohereFinalRecognizer(
    private val openDecoder: () -> NativeWordDecoder,
    private val openVad: () -> FrameProbabilityVad,
    private val profile: CohereFinalProfile = CohereFinalProfile.DEFAULT,
    private val callbacks: Recognizer.Callbacks,
    private val cache: CohereRawCache = CohereRawCache.Empty,
    private val modelIdentity: String = SpeechModel.COHERE_NANO.identity,
    private val languageProvider: () -> CohereLanguage.Classifier? = CohereLanguage::defaultClassifier,
    private val pcmScratch: File = File.createTempFile("cassini-cohere-pcm-", ".f32"),
    restored: RecognitionState? = null,
    replay: ((Long, (FloatArray, Int) -> Unit) -> Unit)? = null,
) : Recognizer {
    private val pcmFile = PcmFile(pcmScratch, deleteOnClose = true)
    private val filter = SileroInputFilter()
    private val spans = ArrayList<CohereSpan>()
    private var vad: FrameProbabilityVad? = null
    private var decoder: NativeWordDecoder? = null
    private val gate = WhistleSpeechGate(
        probability = { frame ->
            val detector = vad ?: openVad().also { vad = it }
            detector.probability(filter.process(frame))
        },
        onSegment = { seg -> spans += CohereSpan(seg.startSample, seg.endSample, seg.reason) },
    )
    private val began = System.nanoTime()
    private var position = 0L
    private var settledMs = 0L
    private var closed = false
    private var finalizedWords: List<Word> = emptyList()
    private var detectedLanguage: String = Transcript.UNDETERMINED
    private var activeProfile: CohereFinalProfile = profile
    private var completedGroups = 0
    private var finished = false

    override var totalMs: Long = 0L
    override var inferenceMs: Long = 0L
        private set
    override val positionSamples: Long get() = position
    override val doneMs: Long get() = settledMs
    override val segmentation: String
        get() = "desktop Silero v6.3 SpeechGate (${SileroInputFilter.STAGE}); profile ${activeProfile.id}"
    override val language: String get() = detectedLanguage

    init {
        if (restored != null) {
            try {
                restoreState(restored, replay)
            } catch (
                @Suppress("TooGenericExceptionCaught")
                error: Throwable,
            ) {
                runCatching { close() }.onFailure { error.addSuppressed(it) }
                throw error
            }
        }
    }

    private fun restoreState(
        restored: RecognitionState,
        replay: ((Long, (FloatArray, Int) -> Unit) -> Unit)?,
    ) {
        requireMatch(restored.whistle == null, "Whistle progress cannot resume through Cohere Transcribe 2 Nano")
        val resume = restored.cohere
        requireMatch(resume != null, "Not a Cohere checkpoint")
        val checked = checkNotNull(resume)
        requireMatch(
            checked.pcmVersion == CohereResume.CURRENT_PCM_VERSION,
            "Incompatible Cohere PCM pipeline version: ${checked.pcmVersion}",
        )
        val restoredProfile = CohereFinalProfile.of(checked.profile)
        requireMatch(restoredProfile != null, "Unknown Cohere profile: ${checked.profile}")
        activeProfile = checkNotNull(restoredProfile)
        inferenceMs = restored.inferenceMs
        position = restored.chunks.end
        finalizedWords = restored.chunks.words
        detectedLanguage = checked.language
        completedGroups = checked.completedGroups
        finished = checked.finished
        settledMs = finalizedWords.lastOrNull()?.endMs ?: 0L
        if (!finished && position > 0L) {
            requireMatch(replay != null, "Cohere resume requires audio replay")
            checkNotNull(replay).invoke(position) { samples, count ->
                callbacks.checkReplayActive()
                pcmFile.append(samples, count)
                gate.accept(samples, count)
            }
        }
    }

    private fun requireMatch(condition: Boolean, message: String) {
        if (!condition) throw RecognitionCheckpointMismatch(message)
    }

    override fun accept(samples: FloatArray, count: Int) {
        check(!closed) { "CohereFinalRecognizer is closed" }
        require(count in 0..samples.size)
        if (count == 0) return
        requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
        pcmFile.append(samples, count)
        gate.accept(samples, count)
        position += count
    }

    override fun finish(durationMs: Long): Transcript {
        check(!closed) { "CohereFinalRecognizer is closed" }
        requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
        val transcript = if (finished) {
            Transcript(finalizedWords, detectedLanguage)
        } else {
            gate.finish()
            vad?.close()
            vad = null
            val emittedSoFar = ArrayList(finalizedWords)
            val result = CohereFinalPipeline.finalizeTrack(
                originalSpans = spans,
                readSlice = ::readPcmSlice,
                decodeRaw = ::decodeSpanPcm,
                profile = activeProfile,
                modelIdentity = modelIdentity,
                cache = cache,
                speaker = DEFAULT_SPEAKER,
                audioEndMs = durationMs.takeIf { it > 0L },
                languageProvider = languageProvider,
                onSegment = { span, pcm, placedWords -> emitSegment(span, pcm, placedWords, durationMs, emittedSoFar) },
                skipGroups = completedGroups,
                initialWords = finalizedWords,
                checkActive = {
                    requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
                    callbacks.checkReplayActive()
                },
                onGroupComplete = { groupsDone, wordsSoFar, langSoFar ->
                    completedGroups = groupsDone
                    finalizedWords = wordsSoFar
                    detectedLanguage = langSoFar
                    callbacks.onCheckpoint()
                },
            )
            finalizedWords = result.transcript.words
            detectedLanguage = result.transcript.language
            finished = true
            result.transcript
        }
        settledMs = durationMs
        callbacks.onProgress(
            Parakeet.Progress(
                doneMs = durationMs,
                totalMs = durationMs,
                elapsedMs = (System.nanoTime() - began) / NANOS_PER_MS,
                words = finalizedWords,
            ),
        )
        return transcript
    }

    private fun decodeSpanPcm(pcm: FloatArray): List<Word> {
        requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
        val recognizer = decoder ?: openDecoder().also { decoder = it }
        val started = System.nanoTime()
        val timed = recognizer.decode(PcmAudio(pcm, CohereFinal.RATE), 0, pcm.size, 0, 0)
        inferenceMs += (System.nanoTime() - started) / NANOS_PER_MS
        return timed.map { it.word }
    }

    private fun emitSegment(
        span: CohereSpan,
        pcm: FloatArray,
        placedWords: List<Word>,
        durationMs: Long,
        emittedSoFar: MutableList<Word>,
    ): List<Word> {
        val startMs = TrackPlacement.wordMs(0.0, span.startSample)
        val endMs = TrackPlacement.wordMs(0.0, span.endSample)
        callbacks.onStage(startMs, endMs, decoder == null)
        val relativeWords = placedWords.map { w ->
            w.copy(startMs = maxOf(0L, w.startMs - startMs), endMs = maxOf(0L, w.endMs - startMs))
        }
        val assigned = callbacks.onChunk(PcmAudio(pcm, CohereFinal.RATE), startMs, Transcript(relativeWords))
        val updated = assigned.words.map { w ->
            w.copy(startMs = w.startMs + startMs, endMs = w.endMs + startMs)
        }
        emittedSoFar += updated
        settledMs = endMs
        callbacks.onProgress(
            Parakeet.Progress(
                doneMs = settledMs,
                totalMs = totalMs.takeIf { it > 0L }?.let { maxOf(it, settledMs) } ?: durationMs,
                elapsedMs = (System.nanoTime() - began) / NANOS_PER_MS,
                words = emittedSoFar.toList(),
            ),
        )
        return updated
    }

    override fun checkpoint(): RecognitionState = RecognitionState(
        inferenceMs = inferenceMs,
        chunks = IncrementalState(position, position, FloatArray(0), finalizedWords),
        cohere = CohereResume(
            profile = activeProfile.id,
            finished = finished,
            completedGroups = completedGroups,
            language = detectedLanguage,
            pcmVersion = CohereResume.CURRENT_PCM_VERSION,
        ),
    )

    override fun close() {
        if (closed) return
        closed = true
        try {
            vad?.close()
        } finally {
            try {
                decoder?.close()
            } finally {
                pcmFile.close()
            }
        }
    }

    private fun readPcmSlice(start: Long, end: Long): FloatArray {
        val total = (end - start).toInt()
        val out = FloatArray(total)
        var offset = 0
        while (offset < total) {
            val chunk = minOf(READ_CHUNK_SAMPLES, total - offset)
            val part = pcmFile.read((start + offset).toInt(), chunk)
            part.copyInto(out, offset)
            offset += chunk
        }
        return out
    }

    companion object {
        private const val DEFAULT_SPEAKER = "spk_1"
        private const val NANOS_PER_MS = 1_000_000L
        private const val READ_CHUNK_SAMPLES = 8 * CohereFinal.RATE
    }
}
