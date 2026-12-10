package io.codemyriad.cassini.recording

import androidx.lifecycle.SavedStateHandle
import io.codemyriad.cassini.core.audio.RecordingSpace
import io.codemyriad.cassini.core.format.Word
import io.codemyriad.cassini.ui.components.SpeakerNameUi
import io.codemyriad.cassini.ui.components.WaveformLevels
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Deterministic tests for [RecordingLiveBoard] and [RecordingViewModel] live transcript propagation (D-1337).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RecordingLiveTranscriptTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun word(text: String, startMs: Long, endMs: Long, speaker: String = "speaker_0"): Word =
        Word(speaker = speaker, startMs = startMs, endMs = endMs, text = text)

    private fun active(noteId: String = "n1", pause: RecordingPause? = null) = RecordingState.Active(
        noteId = noteId,
        title = "Weekly sync",
        defaultTitle = "Voice note 8 Oct, 08:14",
        format = CaptureFormat.OPUS,
        sampleRateHz = 48_000,
        elapsedMs = 15_000L,
        pause = pause,
        space = RecordingSpace(spaceMs = 111_600_000L),
        warning = null,
    )

    @Test
    fun liveBoardIsMonotonicPerNoteAndResetsOnNewNote() {
        val board = RecordingLiveBoard()
        val first = listOf(word("Hello", 0, 500), word("world", 600, 1_100))
        val longer = first + word("again", 1_500, 2_000)

        board.publish("n1", 5_000L, emptyList())
        assertNull("Empty word batches must not overwrite board", board.state.value)

        board.publish("n1", 10_000L, longer)
        assertEquals(3, board.state.value?.words?.size)

        // Restarting worker replays an earlier doneMs: must never shrink visible words.
        board.publish("n1", 5_000L, first)
        assertEquals(3, board.state.value?.words?.size)
        assertEquals(10_000L, board.state.value?.doneMs)

        // New recording replaces the old one cleanly.
        board.publish("n2", 2_000L, first)
        assertEquals("n2", board.state.value?.noteId)
        assertEquals(2, board.state.value?.words?.size)

        // Clearing another note leaves n2 untouched; clearing n2 empties it.
        board.clear("n1")
        assertNotNull(board.state.value)
        board.clear("n2")
        assertNull(board.state.value)
    }

    @Test
    fun viewModelBuildsDraftTurnsOffMainThreadAndPreservesThemDuringFinishing() = runTest(dispatcher) {
        val board = RecordingLiveBoard()
        val ports = LivePorts(board, dispatcher)
        val viewModel = RecordingViewModel(SavedStateHandle(), ports, sdkInt = 34)
        backgroundScope.launch { viewModel.state.collect {} }
        runCurrent()

        ports.state.value = active(noteId = "n1")
        advanceUntilIdle()
        assertTrue(viewModel.state.value.liveTurns.isEmpty())

        // Stale words from another recording must be ignored.
        board.publish("other", 8_000L, listOf(word("Stale", 0, 500)))
        advanceUntilIdle()
        assertTrue(viewModel.state.value.liveTurns.isEmpty())

        // Active recording words appear with unsettled tail (doneMs - 2000ms = 1000ms).
        val liveWords = listOf(
            word("Settled", 500L, 1_000L),
            word("tail", 1_100L, 2_500L),
        )
        board.publish("n1", 3_000L, liveWords)
        advanceUntilIdle()
        val activeTurns = viewModel.state.value.liveTurns
        assertEquals(1, activeTurns.size)
        assertEquals(listOf("Settled", "tail"), activeTurns.single().words.map { it.text })
        assertEquals(1, activeTurns.single().unsettledFrom)
        assertEquals(SpeakerNameUi.Placeholder(1, null), activeTurns.single().name)

        // Waveform ticks alone must not rebuild the turns list.
        ports.levels.value = WaveformLevels(WaveformLevels.Empty.bars, 4_000L)
        advanceUntilIdle()
        assertSame(activeTurns, viewModel.state.value.liveTurns)

        board.publish("n1", 3_000L, liveWords, labels = mapOf("speaker_0" to "Alex"))
        advanceUntilIdle()
        val promoted = viewModel.state.value.liveTurns.single()
        assertEquals(activeTurns.single().id, promoted.id)
        assertEquals(activeTurns.single().words, promoted.words)
        assertEquals(SpeakerNameUi.Named("Alex"), promoted.name)
        assertTrue(promoted.auto)

        // Pausing settles the displayed words without clearing them.
        ports.state.value = active(noteId = "n1", pause = RecordingPause.USER)
        advanceUntilIdle()
        val pausedTurns = viewModel.state.value.liveTurns
        assertEquals(1, pausedTurns.size)
        assertNull(pausedTurns.single().unsettledFrom)

        // Finishing keeps turns visible (no flash to empty while saving).
        ports.state.value = RecordingState.Finishing("n1", "Weekly sync", 15_000L)
        advanceUntilIdle()
        assertEquals(1, viewModel.state.value.liveTurns.size)
        assertNull(viewModel.state.value.liveTurns.single().unsettledFrom)

        // Idle / new recording clears old turns.
        ports.state.value = RecordingState.Idle
        advanceUntilIdle()
        assertTrue(viewModel.state.value.liveTurns.isEmpty())
    }

    private class LivePorts(
        board: RecordingLiveBoard,
        override val compute: CoroutineDispatcher,
    ) : RecordingPorts {
        override val state = MutableStateFlow<RecordingState>(RecordingState.Idle)
        override val levels = MutableStateFlow(WaveformLevels.Empty)
        override val liveTranscript: Flow<RecordingLiveTranscript?> = board.state
        override fun placeholderLabel(number: Int): String = "Intervenant $number"
        override fun start(title: String): Boolean = true
        override fun setTitle(title: String) = Unit
        override fun pause() = Unit
        override fun resume() = Unit
        override fun finish(title: String?) = Unit
        override fun dismissEnded() = Unit
        override suspend fun modelsMissing(): Boolean = false
        override suspend fun lastFormat(): CaptureFormat? = CaptureFormat.OPUS
        override suspend fun notificationsAsked(): Boolean = true
        override suspend fun markNotificationsAsked() = Unit
    }
}
