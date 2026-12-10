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

            val id = board.begin(ADDRESS, NAME, 12_000, fresh = true)
            val recording = expectMostRecentItem()
            assertEquals(RecorderLiveStatus.RECORDING, recording.status)
            assertEquals(12_000L, recording.recordingMs)
            assertEquals("Voice recorder", recording.deviceName)
            assertTrue(recording.turns.isEmpty())

            board.words(id, 3_000, FIRST)
            val first = expectMostRecentItem()
            assertEquals(listOf("Hello there."), first.turns.map { turnText(it.words) })
            // The last 2 s can still change: drawn as unsettled, as the meeting's draft draws them.
            assertEquals(1, first.turns.single().unsettledFrom)

            board.words(id, 9_000, FIRST + SECOND)
            val second = expectMostRecentItem()
            assertEquals(2, second.turns.size)
            assertEquals(SpeakerNameUi.Placeholder(1), second.turns[0].name)
            assertEquals(SpeakerNameUi.Placeholder(2), second.turns[1].name)

            board.recording(id, 13_000)
            val ticked = expectMostRecentItem()
            assertSame("the timer alone does not build the turns again", second.turns, ticked.turns)

            board.words(id, 9_000, FIRST + SECOND, mapOf(FIRST.first().speaker to "Alex"))
            val promoted = expectMostRecentItem().turns
            assertEquals(second.turns.map { it.id }, promoted.map { it.id })
            assertEquals(SpeakerNameUi.Named("Alex"), promoted.first().name)
            assertTrue(promoted.first().auto)

            board.interrupted(id)
            val reconnecting = expectMostRecentItem()
            assertEquals(RecorderLiveStatus.RECONNECTING, reconnecting.status)
            assertEquals(2, reconnecting.turns.size)

            // A worker restarted from its checkpoint: fewer words and an earlier time are ignored.
            val reconnected = board.begin(ADDRESS, NAME, 14_000, fresh = false)
            assertEquals("a reconnect continues the same recording", id, reconnected)
            board.words(id, 4_000, FIRST)
            assertEquals(2, expectMostRecentItem().turns.size)

            board.saving(id)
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
            val id = board.begin(ADDRESS, NAME, 5_000, fresh = true)
            board.words(id, 4_000, FIRST + SECOND)
            board.saving(id)
            board.saved(id, "note-7")
            assertEquals(RecorderLiveEffect.OpenNote("note-7"), awaitItem())
            // Repeated board writes for the same note do not open it again.
            board.saved(id, "note-7")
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
            val id = board.begin(ADDRESS, NAME, 5_000, fresh = true)
            board.words(id, 4_000, FIRST)
            board.ended(id)
            val ended = expectMostRecentItem()
            assertEquals(RecorderLiveStatus.ENDED, ended.status)
            assertEquals(1, ended.turns.size)

            // The next recording starts from an empty transcript.
            board.begin(ADDRESS, "REC_0002.wav", 1_000, fresh = true)
            val next = expectMostRecentItem()
            assertEquals(RecorderLiveStatus.RECORDING, next.status)
            assertTrue(next.turns.isEmpty())
        }
    }

    @Test fun aReplacedFileWithTheSameNameStartsAnEmptyTranscriptAndTimer() = runTest {
        val viewModel = RecorderLiveViewModel(ports)
        viewModel.state.test {
            awaitItem()
            val old = board.begin(ADDRESS, NAME, 60_000, fresh = true)
            board.words(old, 50_000, FIRST + SECOND)
            assertEquals(2, expectMostRecentItem().turns.size)
            board.interrupted(old)

            // The recorder reused the number while the link was down: the app copies it from its first byte.
            val replacement = board.begin(ADDRESS, NAME, 3_000, fresh = true)
            assertTrue(replacement != old)
            val replaced = expectMostRecentItem()
            assertEquals(3_000L, replaced.recordingMs)
            assertTrue(replaced.turns.isEmpty())

            // A late word of the old worker changes nothing; the new one's first words show at once.
            board.words(old, 55_000, FIRST + SECOND)
            board.words(replacement, 1_500, FIRST)
            assertEquals(listOf("Hello there."), expectMostRecentItem().turns.map { turnText(it.words) })
        }
    }

    @Test fun anotherRecorderWithTheSameFileNameIsAnotherRecording() {
        val first = board.begin(ADDRESS, NAME, 10_000, fresh = false)
        board.words(first, 8_000, FIRST)
        val other = board.begin("66:77:88:99:AA:BB", NAME, 1_000, fresh = false)
        assertTrue(other != first)
        assertTrue(board.state.value!!.words.isEmpty())
        // An import of the first recorder's file does not touch the other recorder's live recording.
        board.saved(ADDRESS, NAME, "note-1")
        assertEquals(RecorderLive.Phase.RECORDING, board.state.value!!.phase)
    }

    @Test fun recorderScreenOffersTheLiveTranscriptOnlyWhileARecordingIsLive() = runTest {
        val screenPorts = LiveScreenPorts(board)
        val viewModel = RecorderViewModel(screenPorts)
        viewModel.state.test {
            assertEquals(false, awaitItem().live)
            val id = board.begin(ADDRESS, NAME, 1_000, fresh = true)
            assertEquals(true, expectMostRecentItem().live)
            board.saving(id)
            expectNoEvents()
            assertEquals("saving is still live", true, viewModel.state.value.live)
            board.saved(id, "note-1")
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
        const val ADDRESS = "00:11:22:33:44:55"
        const val NAME = "REC_0001.wav"
        val FIRST = listOf(Word("s1", 0, 600, "Hello"), Word("s1", 700, 1_400, "there."))
        val SECOND = listOf(
            Word("s2", 5_000, 5_400, "How"),
            Word("s2", 5_500, 5_800, "are"),
            Word("s2", 5_900, 6_400, "you?"),
        )
    }
}
