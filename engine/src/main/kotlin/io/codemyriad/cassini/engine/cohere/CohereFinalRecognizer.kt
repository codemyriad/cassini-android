package io.codemyriad.cassini.engine.cohere

import io.codemyriad.cassini.core.Failure
import io.codemyriad.cassini.core.asr.CohereFinal
import io.codemyriad.cassini.core.asr.CohereFinalProfile
import io.codemyriad.cassini.core.asr.CohereLanguage
import io.codemyriad.cassini.core.asr.CohereRawCache
import io.codemyriad.cassini.core.asr.CohereSpan
import io.codemyriad.cassini.core.asr.IncrementalState
import io.codemyriad.cassini.core.asr.SileroInputFilter
import io.codemyriad.cassini.core.asr.whistle.WhistleSpeechGate
import io.codemyriad.cassini.core.audio.PcmAudio
import io.codemyriad.cassini.core.audio.PcmFile
import io.codemyriad.cassini.core.checkpoint.RecognitionState
import io.codemyriad.cassini.core.format.Transcript
import io.codemyriad.cassini.core.format.Word
import io.codemyriad.cassini.core.models.SpeechModel
import io.codemyriad.cassini.core.requireUser
import io.codemyriad.cassini.engine.asr.NativeWordDecoder
import io.codemyriad.cassini.engine.asr.Parakeet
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

    override var totalMs: Long = 0L
    override var inferenceMs: Long = 0L
        private set
    override val positionSamples: Long get() = position
    override val doneMs: Long get() = settledMs
    override val segmentation: String =
        "desktop Silero v6.3 SpeechGate (${SileroInputFilter.STAGE}); profile ${profile.id}"
    override val language: String get() = detectedLanguage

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
        gate.finish()
        vad?.close()
        vad = null

        val emittedSoFar = ArrayList<Word>()
        val result = CohereFinalPipeline.finalizeTrack(
            originalSpans = spans,
            readSlice = ::readPcmSlice,
            decodeRaw = ::decodeSpanPcm,
            profile = profile,
            modelIdentity = modelIdentity,
            cache = cache,
            speaker = DEFAULT_SPEAKER,
            audioEndMs = durationMs.takeIf { it > 0L },
            languageProvider = languageProvider,
            onSegment = { span, pcm, placedWords -> emitSegment(span, pcm, placedWords, durationMs, emittedSoFar) },
        )
        finalizedWords = result.transcript.words
        detectedLanguage = result.transcript.language
        settledMs = durationMs
        callbacks.onProgress(
            Parakeet.Progress(
                doneMs = durationMs,
                totalMs = durationMs,
                elapsedMs = (System.nanoTime() - began) / NANOS_PER_MS,
                words = finalizedWords,
            ),
        )
        return result.transcript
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
        val startMs = CohereFinal.wordMs(0.0, span.startSample)
        val endMs = CohereFinal.wordMs(0.0, span.endSample)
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
