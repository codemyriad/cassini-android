package io.codemyriad.cassini.engine.cohere

import io.codemyriad.cassini.core.asr.CohereFinalProfile
import io.codemyriad.cassini.core.asr.IncrementalState
import io.codemyriad.cassini.core.checkpoint.RecognitionState
import io.codemyriad.cassini.core.checkpoint.WhistleResume
import io.codemyriad.cassini.core.format.Transcript
import io.codemyriad.cassini.core.models.ModelCatalog
import io.codemyriad.cassini.core.models.SpeechModel
import io.codemyriad.cassini.engine.job.CohereRecognizers
import io.codemyriad.cassini.engine.job.JobProvenance
import io.codemyriad.cassini.engine.job.Recognizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.math.PI
import kotlin.math.sin

/**
 * Cohere Transcribe 2 Nano through the job's recognizer seam (D-1341): the same incremental windows as Parakeet, with
 * [FakeTranscribe] standing in for transcribe.cpp, so the words land on the recording clock without a native library.
 */
class CohereRecognizersTest {
    @get:Rule val folder = TemporaryFolder()

    private val chunks = mutableListOf<Long>()
    private val callbacks = Recognizer.Callbacks(
        { _, start, transcript ->
            chunks += start
            transcript
        },
        { _, _, _ -> },
        { },
    )

    private fun voiced(seconds: Int) = FloatArray(seconds * RATE) { (0.3 * sin(2 * PI * 220 * it / RATE)).toFloat() }

    private fun alwaysSpeechVad(): FrameProbabilityVad = object : FrameProbabilityVad {
        override fun probability(frame512: FloatArray): Float = 0.9f
        override fun reset() = Unit
        override fun close() = Unit
    }

    @Test fun aLongRecordingIsDecodedSpanBySpanOnTheRecordingClock() {
        val runtime = FakeTranscribe()
        val model = folder.newFile("cohere.gguf").absolutePath
        val factory = CohereRecognizers(
            model = { model },
            detector = { "fake-vad" },
            runtime = runtime,
            expectedModelSha256 = null,
            openVad = { alwaysSpeechVad() },
        )
        val transcript = factory.open(null, callbacks).use { recognizer ->
            assertNull(runtime.opened) // The model loads at finalization.
            val audio = voiced(40)
            var offset = 0
            while (offset < audio.size) {
                val count = minOf(4_000, audio.size - offset)
                recognizer.accept(audio.copyOfRange(offset, offset + count), count)
                offset += count
            }
            assertTrue(CohereFinalProfile.DEFAULT.id in recognizer.segmentation)
            recognizer.finish(40_000).also { assertEquals(Transcript.UNDETERMINED, recognizer.language) }
        }
        assertEquals(model, runtime.opened!!.first)
        assertTrue(runtime.opened!!.second in 1..4)
        assertEquals(1, runtime.closes)
        assertTrue("multiple SpeechGate spans: $chunks", chunks.size >= 2)
        val starts = transcript.words.map { it.startMs }
        assertTrue(transcript.words.isNotEmpty())
        assertEquals(starts.sorted(), starts)
        assertTrue("words reach past the first 15 s span: ${starts.last()}", starts.last() > 15_000)
        assertTrue(starts.last() < 40_000)
        assertEquals(Transcript.UNDETERMINED, transcript.language)
    }

    @Test fun whistleProgressNeverResumesThroughCohere() {
        val factory = CohereRecognizers(
            model = { "unused" },
            detector = { "unused" },
            runtime = FakeTranscribe(),
            expectedModelSha256 = null,
            openVad = { alwaysSpeechVad() },
        )
        val chunks = IncrementalState(0, 0, FloatArray(0), emptyList())
        val whistle = RecognitionState(0, chunks, whistle = WhistleResume("pipeline", false, "0".repeat(64)))
        assertThrows(IllegalArgumentException::class.java) { factory.open(whistle, callbacks) }
    }

    @Test fun provenanceNamesTheRuntimeThePinnedModelAndTheProfile() {
        val record = JobProvenance.recognition(
            Transcript.UNDETERMINED,
            10,
            "s",
            0,
            SpeechModel.COHERE_NANO,
            CohereFinalProfile.CONTEXT_FINAL,
        )
        assertEquals("transcribe.cpp", record.getString("backend"))
        assertEquals("CohereLabs/cohere-transcribe-2.0-nano Q4_K_M", record.getString("model"))
        assertEquals(CohereFinalProfile.CONTEXT_FINAL.id, record.getString("x-recognitionProfile"))
        assertTrue(ModelCatalog.COHERE_NANO_REVISION in record.getString("version"))
        assertTrue(ModelCatalog.TRANSCRIBE_CPP_REVISION in record.getString("version"))
    }

    private companion object {
        const val RATE = 16_000
    }
}
