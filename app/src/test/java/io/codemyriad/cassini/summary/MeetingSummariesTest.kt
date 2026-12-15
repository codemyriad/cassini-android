package io.codemyriad.cassini.summary

import androidx.test.core.app.ApplicationProvider
import io.codemyriad.cassini.AppGraph
import io.codemyriad.cassini.core.format.DocumentState
import io.codemyriad.cassini.core.library.AudioKind
import io.codemyriad.cassini.core.library.Origin
import io.codemyriad.cassini.core.llm.LlamaLaunch
import io.codemyriad.cassini.core.llm.LlmCompletion
import io.codemyriad.cassini.core.llm.LlmRequest
import io.codemyriad.cassini.core.llm.LocalLlmTiers
import io.codemyriad.cassini.core.llm.PhoneTierPolicy
import io.codemyriad.cassini.core.llm.TierSelection
import io.codemyriad.cassini.data.AppPaths
import io.codemyriad.cassini.data.CassiniDispatchers
import io.codemyriad.cassini.data.db.NoteCache
import io.codemyriad.cassini.data.db.NoteEntity
import io.codemyriad.cassini.data.db.NoteSummary
import io.codemyriad.cassini.data.db.SpeakerEntity
import io.codemyriad.cassini.data.db.VariantEntity
import io.codemyriad.cassini.data.db.WordEntity
import io.codemyriad.cassini.engine.llm.SummarySession
import io.codemyriad.cassini.processing.AppVisibility
import io.codemyriad.cassini.recording.FakeCaptureSource
import io.codemyriad.cassini.recording.FakePlatform
import io.codemyriad.cassini.recording.RecordingState
import io.codemyriad.cassini.testing.NoUncaughtCoroutines
import io.codemyriad.cassini.ui.note.SummaryStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class MeetingSummariesTest {
    @get:Rule(order = Int.MIN_VALUE)
    val uncaught = NoUncaughtCoroutines()

    @get:Rule val folder = TemporaryFolder()
    private lateinit var graph: AppGraph
    private val summaries get() = graph.summaries
    private val visibility = object : AppVisibility {
        override val visible = MutableStateFlow(false)
    }
    private val session = BlockingSession()

    @Before fun setup() = runBlocking(Dispatchers.IO) {
        val platform = FakePlatform()
        val config = AppGraph.Config(
            paths = AppPaths(folder.newFolder(), folder.newFolder(), modelRoot = folder.newFolder()),
            dispatchers = CassiniDispatchers(Dispatchers.IO, Dispatchers.Default, Dispatchers.Unconfined),
            processing = AppGraph.ProcessingHooks(visibility = visibility),
            recording = AppGraph.RecordingHooks(platform = platform, capture = FakeCaptureSource()),
        )
        graph = AppGraph(ApplicationProvider.getApplicationContext(), config)
        platform.controller = { graph.recording }
        summaries.runtime = session
        seed("Alex")
    }

    private suspend fun seed(name: String, id: String = "id") {
        val note = NoteEntity(
            id, "Original", createdAt = 1, addedAt = 2, origin = Origin.RECORDED,
            audioFile = "file", audioKind = AudioKind.DOCUMENT, documentState = DocumentState.OK, updatedAt = 3,
        )
        val variant = VariantEntity(id, "v", 0, true, wordCount = 1)
        val speaker = SpeakerEntity(id, "v", "a", 0, name, false)
        val text = "We decided to start the Orion billing migration on Friday."
        val word = WordEntity(id, "v", 0, 0, 100, "a", text)
        val cache = NoteCache(note, listOf(variant), listOf(speaker), listOf(word), text)
        graph.ready.await().database.cache().replaceCache(cache)
    }

    @After fun close() = graph.close()

    @Test fun speakerRenameKeepsThePreviousSummaryWithAWarning() = runBlocking(Dispatchers.IO) {
        val dao = graph.ready.await().database.summaries()
        val digest = requireNotNull(dao.input("id", graph::speakerLabel)).digest
        assertTrue(dao.publish(NoteSummary("id", digest = digest, body = "Saved"), null, graph::speakerLabel, 1))
        assertEquals(SavedSummary("Saved", false), summaries.saved("id").first())
        seed("Morgan")
        assertEquals(SavedSummary("Saved", true), summaries.saved("id").first())
    }

    @Test fun recordingWaitsForLoadToStop() = runBlocking(Dispatchers.IO) {
        session.blockLoad = true
        start()
        assertTrue(graph.recording.start(""))
        withTimeout(TIMEOUT) { graph.recording.state.first { it is RecordingState.Active } }
        assertStopped()
        graph.recording.finish()
        withTimeout(TIMEOUT) { graph.recording.state.first { it is RecordingState.Ended } }
        Unit
    }

    @Test fun speechWaitsForDecodeToStop() = runBlocking(Dispatchers.IO) {
        start()
        graph.withSpeechModels { assertStopped() }
    }

    @Test fun pressureStopsDecodeAndClearsStatus() = runBlocking(Dispatchers.IO) {
        start()
        summaries.pressure()
        assertStopped()
    }

    @Test fun backgroundWorkSurvivesPressureUntilVisibleAndCancelClearsPending() = runBlocking(Dispatchers.IO) {
        val dao = graph.ready.await().database.summaries()
        summaries.enqueue("id")
        summaries.pressure()
        assertEquals(listOf("id"), dao.pending())
        assertFalse(summaries.busy)
        visibility.visible.value = true
        withTimeout(TIMEOUT) { session.entered.await() }
        summaries.cancel("id")
        awaitCleanup()
        assertTrue(dao.pending().isEmpty())
        assertNull(dao.saved("id")?.body)
    }

    @Test fun speechPreemptsBothActiveAndWaitingSummaries() = runBlocking(Dispatchers.IO) {
        seed("Alex", "second")
        val dao = graph.ready.await().database.summaries()
        summaries.enqueue("id")
        summaries.enqueue("second")
        visibility.visible.value = true
        withTimeout(TIMEOUT) {
            session.entered.await()
            summaries.status.first { it.size == 2 }
            graph.withSpeechModels {
                summaries.status.first { it.isEmpty() }
                assertTrue(session.closed)
                assertEquals(1, session.opens.get())
                assertEquals(setOf("id", "second"), dao.pending().toSet())
            }
        }
    }

    @Test fun foregroundDuringRecordingKeepsPending() = runBlocking(Dispatchers.IO) {
        assertTrue(graph.recording.start(""))
        withTimeout(TIMEOUT) { graph.recording.state.first { it is RecordingState.Active } }
        try {
            assertDeferred()
        } finally {
            graph.recording.finish()
            withTimeout(TIMEOUT) { graph.recording.state.first { it is RecordingState.Ended } }
        }
    }

    @Test fun temporaryTierShortageKeepsPendingUntilRetry() = runBlocking(Dispatchers.IO) {
        session.available = false
        assertDeferred()
        session.available = true
        summaries.resumePending()
        withTimeout(TIMEOUT) { session.entered.await() }
        summaries.cancel("id")
        awaitCleanup()
        assertTrue(graph.ready.await().database.summaries().pending().isEmpty())
    }

    private suspend fun assertDeferred() {
        summaries.enqueue("id")
        withTimeout(TIMEOUT) {
            // Hold the lock to observe the foreground retry before it checks resources.
            summaries.models.lock.withLock {
                visibility.visible.value = true
                summaries.status.first { it["id"] == SummaryStatus.RUNNING }
            }
            summaries.status.first { it["id"] != SummaryStatus.RUNNING }
        }
        assertNull(summaries.status.value["id"])
        assertEquals(0, session.opens.get())
        assertEquals(listOf("id"), graph.ready.await().database.summaries().pending())
    }

    @Test fun unsupportedInstalledModelIsTerminal() = runBlocking(Dispatchers.IO) {
        session.available = false
        session.supported = false
        summaries.enqueue("id")
        visibility.visible.value = true
        withTimeout(TIMEOUT) { summaries.status.first { it["id"] == SummaryStatus.LIMITED } }
        summaries.models.lock.withLock {
            assertTrue(graph.ready.await().database.summaries().pending().isEmpty())
        }
    }

    @Test fun failedDecodeDoesNotRetryOnForeground() = assertTerminalFailure(IllegalStateException())

    @Test fun missingNativeSymbolDoesNotRetryOnForeground() = assertTerminalFailure(UnsatisfiedLinkError())

    private fun assertTerminalFailure(failure: Throwable) = runBlocking(Dispatchers.IO) {
        val dao = graph.ready.await().database.summaries()
        session.failure = failure
        summaries.enqueue("id")
        visibility.visible.value = true
        withTimeout(TIMEOUT) { summaries.status.first { it["id"] == SummaryStatus.FAILED } }
        assertTrue(session.closed)
        assertTrue(dao.pending().isEmpty())
        assertNull(dao.saved("id")?.body)

        visibility.visible.value = false
        visibility.visible.value = true
        summaries.resumePending()
        assertEquals(1, session.opens.get())
        assertEquals(SummaryStatus.FAILED, summaries.status.value["id"])
    }

    private suspend fun start() {
        summaries.start("id")
        withTimeout(TIMEOUT) { session.entered.await() }
        assertTrue(summaries.busy)
    }

    private suspend fun assertStopped() {
        awaitCleanup()
        assertNull(graph.ready.await().database.summaries().saved("id"))
    }

    private suspend fun awaitCleanup() {
        withTimeout(TIMEOUT) { summaries.status.first { "id" !in it } }
        assertFalse(summaries.busy)
        assertTrue(session.closed)
        assertEquals(0L, session.stopped.count)
    }

    private class BlockingSession : SummaryRuntime, SummarySession {
        val entered = CompletableDeferred<Unit>()
        val stopped = CountDownLatch(1)
        val opens = AtomicInteger()
        var failure: Throwable? = null
        var blockLoad = false
        var closed = false

        var available = true
        var supported = true
        override suspend fun hasSupportedModel() = supported
        override fun installed() = true
        override fun session(model: String) = apply { opens.incrementAndGet() }
        override suspend fun verifiedTier() = if (available) {
            PhoneTierPolicy.select(LocalLlmTiers.bundled(), 8.0, 5.0, 12.0) as TierSelection.Local
        } else {
            null
        }

        override fun load(path: String, launch: LlamaLaunch) {
            if (blockLoad) block()
        }

        override fun complete(request: LlmRequest): LlmCompletion {
            failure?.let { throw it }
            block()
            error("Native decode aborted")
        }

        private fun block() {
            entered.complete(Unit)
            stopped.await()
        }

        override fun stop() = stopped.countDown()
        override fun close() {
            closed = true
        }
    }

    private companion object {
        const val TIMEOUT = 10_000L
    }
}
