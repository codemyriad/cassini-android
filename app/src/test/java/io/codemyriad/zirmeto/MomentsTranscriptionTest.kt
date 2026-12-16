package io.codemyriad.zirmeto

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.codemyriad.zirmeto.core.asr.IncrementalTranscript
import io.codemyriad.zirmeto.core.audio.PcmSource
import io.codemyriad.zirmeto.core.checkpoint.RecognitionState
import io.codemyriad.zirmeto.core.format.ZirmetoDocument
import io.codemyriad.zirmeto.core.format.DocumentState
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.format.markedMoments
import io.codemyriad.zirmeto.core.library.AudioKind
import io.codemyriad.zirmeto.core.library.JobKind
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.core.models.ModelPlan
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.core.speakers.PrintWindow
import io.codemyriad.zirmeto.data.AppPaths
import io.codemyriad.zirmeto.data.ZirmetoDispatchers
import io.codemyriad.zirmeto.data.jobs.ClaimOutcome
import io.codemyriad.zirmeto.data.jobs.EnqueueOutcome
import io.codemyriad.zirmeto.data.models.ModelFetcher
import io.codemyriad.zirmeto.engine.job.AudioSource
import io.codemyriad.zirmeto.engine.job.DiarizerFactory
import io.codemyriad.zirmeto.engine.job.DownloadProgress
import io.codemyriad.zirmeto.engine.job.ExtractedPrint
import io.codemyriad.zirmeto.engine.job.InstallOutcome
import io.codemyriad.zirmeto.engine.job.JobEngines
import io.codemyriad.zirmeto.engine.job.JobEnvironment
import io.codemyriad.zirmeto.engine.job.JobOutcome
import io.codemyriad.zirmeto.engine.job.ModelAccess
import io.codemyriad.zirmeto.engine.job.OpusSinkFactory
import io.codemyriad.zirmeto.engine.job.PrintExtractor
import io.codemyriad.zirmeto.engine.job.Recognizer
import io.codemyriad.zirmeto.engine.job.RecognizerFactory
import io.codemyriad.zirmeto.engine.job.TranscriptionJob
import io.codemyriad.zirmeto.testing.NoUncaughtCoroutines
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.concurrent.Executors

/**
 * End-to-end production path test for D116 marked moments:
 * recording -> markMoment -> TranscriptionJob.seal() (via RepositoryJobStorage) -> adoptSealed().
 */
@RunWith(RobolectricTestRunner::class)
class MomentsTranscriptionTest {
    @get:Rule(order = Int.MIN_VALUE)
    val uncaught = NoUncaughtCoroutines()

    @get:Rule val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val graphs = mutableListOf<AppGraph>()
    private val executor = Executors.newSingleThreadExecutor()
    private val inference = executor.asCoroutineDispatcher()

    private val fixture = File(checkNotNull(System.getProperty("zirmeto.fixtures")), "audio/fleurs-it-short.opus")

    @After fun tearDown() {
        graphs.forEach(AppGraph::close)
        executor.shutdownNow()
    }

    @Test fun recordingMomentsSurviveProductionTranscriptionJobSealAndAdoption() = runBlocking {
        val root = AppPaths(folder.newFolder(), folder.newFolder(), modelRoot = folder.newFolder())
        val graph = AppGraph(
            context,
            AppGraph.Config(
                paths = root,
                dispatchers = ZirmetoDispatchers(Dispatchers.IO, Dispatchers.Default, Dispatchers.Unconfined),
                fetcher = ModelFetcher { _, _, _ -> fail("No model is fetched in this test") },
                network = { false },
            ),
        ).also { graphs += it }
        withTimeout(TIMEOUT_MS) { graph.ready.await() }
        val catalogue = graph.awaitCatalogue()

        // 1. Start a recording and mark moments during recording.
        val id = catalogue.notes.createRecording("Field recording", 1_000L, "opus")
        val capture = File(root.note(id), "capture.opus")
        fixture.copyTo(capture)
        assertTrue(catalogue.notes.markMoment(id, 400L))
        assertTrue(catalogue.notes.markMoment(id, 1_800L))
        assertTrue(catalogue.notes.finishRecording(id, durationMs = 2_500L))

        // 2. Enqueue and run the production TranscriptionJob over RepositoryJobStorage.
        assertTrue(catalogue.jobs.enqueue(id, JobKind.TRANSCRIBE) is EnqueueOutcome.Queued)
        assertTrue(catalogue.jobs.claimNext() is ClaimOutcome.Claimed)

        val job = TranscriptionJob(
            noteId = id,
            storage = catalogue.jobStorage,
            voices = catalogue.jobVoices,
            models = ReadyModels,
            engines = fakeEngines(),
            env = JobEnvironment(
                placeholderLabel = { "Speaker $it" },
                inference = inference,
                io = Dispatchers.IO,
            ),
            speechModel = SpeechModel.INCLUDED,
        )
        assertEquals(JobOutcome.Done, withTimeout(TIMEOUT_MS) { job.run() })

        // 3. Both Room and the adopted document.opus carry the recording's marked moments.
        val row = requireNotNull(catalogue.database.notes().note(id))
        assertEquals(AudioKind.DOCUMENT, row.audioKind)
        assertEquals(DocumentState.OK, row.documentState)
        assertFalse(row.momentsDirty)

        val roomMoments = catalogue.database.notes().moments(id).map { it.atMs }
        val fileMoments = ZirmetoDocument.read(File(root.note(id), "document.opus")).markedMoments.map { it.atMs }
        assertEquals(listOf(400L, 1_800L), roomMoments)
        assertEquals(listOf(400L, 1_800L), fileMoments)
    }

    private fun fakeEngines(): JobEngines = JobEngines(
        recognizers = RecognizerFactory { _, callbacks -> FakeRecognizer(callbacks) },
        diarizers = DiarizerFactory { throw UnsupportedOperationException("No diarizer in this test") },
        prints = object : PrintExtractor {
            override fun compute(
                audio: PcmSource,
                windows: Map<String, List<PrintWindow>>,
                active: () -> Unit,
            ): Map<String, ExtractedPrint> = emptyMap()
        },
        audio = object : AudioSource {
            override fun stream(
                file: File,
                startSample: Long,
                onSamples: (FloatArray, Int) -> Unit,
                onProgress: (Long, Long?) -> Unit,
            ): Long {
                onSamples(FloatArray(16_000), 16_000)
                return 1_000L
            }
        },
        encoders = OpusSinkFactory { _, _ -> throw UnsupportedOperationException("Input is already Opus") },
    )

    private class FakeRecognizer(
        private val callbacks: Recognizer.Callbacks,
    ) : Recognizer {
        override var totalMs: Long = 1_000L
        override val inferenceMs: Long = 10L
        override val segmentation: String = "fixed"
        override val language: String = "en"

        private val chunks = IncrementalTranscript(null) { audio, startMs ->
            callbacks.onChunk(audio, startMs, Transcript(listOf(Word("S1", 0L, 900L, "hello")), language = "en"))
        }

        override val positionSamples: Long get() = chunks.positionSamples
        override val doneMs: Long get() = chunks.doneMs

        override fun accept(samples: FloatArray, count: Int) = chunks.accept(samples, count) { _, _ -> }

        override fun finish(durationMs: Long): Transcript = chunks.finish()

        override fun checkpoint(): RecognitionState = RecognitionState(inferenceMs, chunks.checkpoint())

        override fun close() = Unit
    }

    private object ReadyModels : ModelAccess {
        override suspend fun consented(): Boolean = true
        override fun ready(part: ModelPart): Boolean = part == ModelPart.SPEECH
        override fun plan(): ModelPlan = ModelPlan(emptyList())
        override fun detectorReady(): Boolean = true
        override fun hasValidatedNetwork(): Boolean = false
        override suspend fun install(parts: Set<ModelPart>, onProgress: (DownloadProgress) -> Unit): InstallOutcome =
            InstallOutcome.Installed()
    }

    private companion object {
        const val TIMEOUT_MS = 15_000L
    }
}
