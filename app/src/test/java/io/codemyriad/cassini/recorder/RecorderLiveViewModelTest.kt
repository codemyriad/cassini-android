package io.codemyriad.cassini.recorder

import app.cash.turbine.test
import io.codemyriad.cassini.core.format.Word
import io.codemyriad.cassini.data.recorder.RecorderDevice
import io.codemyriad.cassini.data.recorder.RecorderSettings
import io.codemyriad.cassini.ui.components.SpeakerNameUi
import io.codemyriad.cassini.ui.components.turnText
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The live transcript of a recorder recording (D-1275): board → ViewModel → screen, and the hand-off to the note. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RecorderLiveViewModelTest {
    private val board = RecorderLiveBoard()
    private val ports = FakeLivePorts(board)

    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun showsTheWordsAsTheyAreTranscribedAndKeepsThemThroughSaving() = runTest {
        val viewModel = RecorderLiveViewModel(ports)
        viewModel.state.test {
            assertEquals(RecorderLiveStatus.WAITING, awaitItem().status)

            board.recording(NAME, 12_000)
            val recording = expectMostRecentItem()
            assertEquals(RecorderLiveStatus.RECORDING, recording.status)
            assertEquals(12_000L, recording.recordingMs)
            assertEquals("Voice recorder", recording.deviceName)
            assertTrue(recording.turns.isEmpty())

            board.words(NAME, 3_000, FIRST)
            val first = expectMostRecentItem()
            assertEquals(listOf("Hello there."), first.turns.map { turnText(it.words) })
            // The last 2 s can still change: drawn as unsettled, as the meeting's draft draws them.
            assertEquals(1, first.turns.single().unsettledFrom)

            board.words(NAME, 9_000, FIRST + SECOND)
            val second = expectMostRecentItem()
            assertEquals(2, second.turns.size)
            assertEquals(SpeakerNameUi.Placeholder(1), second.turns[0].name)
            assertEquals(SpeakerNameUi.Placeholder(2), second.turns[1].name)

            board.recording(NAME, 13_000)
            val ticked = expectMostRecentItem()
            assertSame("the timer alone does not build the turns again", second.turns, ticked.turns)

            board.interrupted(NAME)
            val reconnecting = expectMostRecentItem()
            assertEquals(RecorderLiveStatus.RECONNECTING, reconnecting.status)
            assertEquals(2, reconnecting.turns.size)

            // A worker restarted from its checkpoint: fewer words and an earlier time are ignored.
            board.recording(NAME, 14_000)
            board.words(NAME, 4_000, FIRST)
            assertEquals(2, expectMostRecentItem().turns.size)

            board.saving(NAME)
            val saving = expectMostRecentItem()
            assertEquals(RecorderLiveStatus.SAVING, saving.status)
            assertEquals(2, saving.turns.size)
            assertTrue("nothing is unsettled once the recorder stopped", saving.turns.all { it.unsettledFrom == null })
        }
    }

    @Test fun opensTheSavedNoteOnceWithoutAnEmptyFrame() = runTest {
        val viewModel = RecorderLiveViewModel(ports)
        val states = mutableListOf<RecorderLiveUiState>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.state.collect { states += it }
        }
        viewModel.effects.test {
            board.recording(NAME, 5_000)
            board.words(NAME, 4_000, FIRST + SECOND)
            board.saving(NAME)
            board.saved(NAME, "note-7")
            assertEquals(RecorderLiveEffect.OpenNote("note-7"), awaitItem())
            // Repeated board writes for the same note do not open it again.
            board.saved(NAME, "note-7")
            expectNoEvents()
        }
        val afterFirstWords = states.dropWhile { it.turns.isEmpty() }
        assertTrue(afterFirstWords.isNotEmpty())
        assertTrue("turns never vanish during the hand-off", afterFirstWords.all { it.turns.size == 2 })
        assertEquals(RecorderLiveStatus.SAVED, states.last().status)
        collector.cancel()
    }

    @Test fun keepsTheTranscriptWhenTheRecordingEndsWithoutANote() = runTest {
        val viewModel = RecorderLiveViewModel(ports)
        viewModel.state.test {
            awaitItem()
            board.recording(NAME, 5_000)
            board.words(NAME, 4_000, FIRST)
            board.ended(NAME)
            val ended = expectMostRecentItem()
            assertEquals(RecorderLiveStatus.ENDED, ended.status)
            assertEquals(1, ended.turns.size)

            // The next recording starts from an empty transcript.
            board.recording("REC_0002.wav", 1_000)
            val next = expectMostRecentItem()
            assertEquals(RecorderLiveStatus.RECORDING, next.status)
            assertTrue(next.turns.isEmpty())
        }
    }

    @Test fun recorderScreenOffersTheLiveTranscriptOnlyWhileARecordingIsLive() = runTest {
        val screenPorts = LiveScreenPorts(board)
        val viewModel = RecorderViewModel(screenPorts)
        viewModel.state.test {
            assertEquals(false, awaitItem().live)
            board.recording(NAME, 1_000)
            assertEquals(true, expectMostRecentItem().live)
            board.saving(NAME)
            expectNoEvents()
            assertEquals("saving is still live", true, viewModel.state.value.live)
            board.saved(NAME, "note-1")
            assertEquals(false, expectMostRecentItem().live)
        }
        viewModel.effects.test {
            viewModel.onEvent(RecorderEvent.OpenLive)
            assertEquals(RecorderEffect.OpenLive, awaitItem())
        }
    }

    internal class FakeLivePorts(board: RecorderLiveBoard) : RecorderLivePorts {
        override val live: Flow<RecorderLive?> = board.state
        override val deviceName = MutableStateFlow<String?>("Voice recorder")
        override val compute: CoroutineDispatcher = Dispatchers.Unconfined

        override fun placeholderLabel(number: Int): String = "Speaker $number"
    }

    /** The Recorder screen's ports with only what the live entry needs. */
    private class LiveScreenPorts(board: RecorderLiveBoard) : RecorderScreenPorts {
        override val settings = MutableStateFlow(RecorderSettings())
        override val activity = MutableStateFlow<RecorderActivity>(RecorderActivity.Idle)
        override val notes = MutableStateFlow<Map<String, NoteSyncInfo>>(emptyMap())
        override val live: Flow<RecorderLive?> = board.state
        override val companionSupported = true

        override fun readiness(): RadioReadiness = RadioReadiness.READY

        override fun bondedRecorders() = emptyList<RecorderDevice>()

        override fun syncNow() = Unit

        override suspend fun setAutoSync(enabled: Boolean) = Unit

        override suspend fun setSyncWhileRecording(enabled: Boolean) = Unit

        override suspend fun bind(
            device: RecorderDevice,
            pin: suspend (Boolean) -> String?,
        ): BindOutcome = BindOutcome.Cancelled

        override suspend fun forget(device: RecorderDevice) = Unit
    }

    internal companion object {
        const val NAME = "REC_0001.wav"
        val FIRST = listOf(Word("s1", 0, 600, "Hello"), Word("s1", 700, 1_400, "there."))
        val SECOND = listOf(
            Word("s2", 5_000, 5_400, "How"),
            Word("s2", 5_500, 5_800, "are"),
            Word("s2", 5_900, 6_400, "you?"),
        )
    }
}
