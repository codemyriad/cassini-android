package io.codemyriad.zirmeto.playback

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * PlaybackController (architecture 5.9) with a fake player on virtual time: the position flow, the saves (every 5 s,
 * final on pause and leave), focus and noisy pauses, the reload after a document replace, and speaker samples.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackControllerTest {
    private val audio = File("capture.opus")
    private val players = mutableListOf<FakePlayer>()
    private val platform = FakePlaybackPlatform()
    private val saves = mutableListOf<Save>()

    /** When set, prepare waits for it (a long file). */
    private var prepareGate: CompletableDeferred<Unit>? = null

    /** The stored app-wide speed. */
    private val speeds = object : SpeedStore {
        var stored = 1f

        /** When set, the load waits for it (a slow settings read). */
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun load(): Float {
            gate?.await()
            return stored
        }

        override suspend fun save(speed: Float) {
            stored = speed
        }
    }

    private data class Save(val noteId: String, val positionMs: Long, val final: Boolean)

    private fun TestScope.controller(): PlaybackController {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = { testScheduler.currentTime }
        return PlaybackController(
            PlaybackController.Parts(
                scope = backgroundScope,
                main = dispatcher,
                player = { FakePlayer(clock, DURATION_MS) { prepareGate }.also(players::add) },
                platform = platform,
                store = { noteId, positionMs, final -> saves += Save(noteId, positionMs, final) },
                speeds = speeds,
                clock = clock,
                nanos = { testScheduler.currentTime * 1_000_000 },
            ),
        )
    }

    /** D53: the speed applies to the player, is stored for every note, and a change is a jump of the position. */
    @Test fun theSpeedIsAppliedStoredAndKeptForTheNextNote() = runTest {
        speeds.stored = 1.5f
        val playback = controller()
        assertTrue(playback.open(NOTE, audio, positionMs = 0))
        assertEquals("the stored speed applies at open", 1.5f, players.last().appliedSpeed)
        assertEquals(1.5f, playback.state.value.speed)

        val before = playback.state.value.epoch
        playback.setSpeed(2f)
        runCurrent()
        assertEquals(2f, players.last().appliedSpeed)
        assertEquals(2f, playback.state.value.speed)
        assertEquals("stored for the next notes", 2f, speeds.stored)
        assertTrue("a speed change re-anchors the position", playback.state.value.epoch != before)

        assertTrue(playback.reload(File("document.opus")))
        assertEquals("a reload keeps the speed", 2f, players.last().appliedSpeed)
        assertTrue(playback.open(OTHER, File("other.opus"), positionMs = 0))
        runCurrent()
        assertEquals("another note opens at the same speed", 2f, players.last().appliedSpeed)

        playback.setSpeed(1.3f)
        assertEquals("a value between steps snaps to the nearest", 1.25f, playback.state.value.speed)
    }

    @Test fun theSpeedButtonCyclesThroughTheSteps() {
        val seen = generateSequence(1f) { PlaybackSpeeds.next(it) }.take(7).toList()
        assertEquals(listOf(1f, 1.25f, 1.5f, 1.75f, 2f, 0.75f, 1f), seen)
        assertEquals("an unknown stored value is normal speed", 1f, PlaybackSpeeds.nearest(Float.NaN))
    }

    @Test fun eachPositionCarriesItsSampleTimeAndJumpsChangeTheEpoch() = runTest {
        val playback = controller()
        assertTrue(playback.open(NOTE, audio, positionMs = 1_000))
        val opened = playback.state.value.epoch
        playback.play()
        advanceTimeBy(1_000)
        runCurrent()
        val ticked = playback.state.value
        assertEquals("read with the position (the last tick)", 900_000_000L, ticked.sampledAtNanos)
        assertEquals(1_900L, ticked.positionMs)
        assertEquals("playing on is no jump", opened, ticked.epoch)
        playback.seekTo(100)
        val sought = playback.state.value.epoch
        assertTrue("a seek is a jump", sought != opened)

        assertTrue(playback.playRange(NOTE, startMs = 2_000, endMs = 2_300))
        val sampled = playback.state.value.epoch
        assertTrue("a sample is a jump", sampled != sought)
        advanceTimeBy(500)
        runCurrent()
        assertFalse(playback.state.value.sample)
        val ended = playback.state.value.epoch
        assertTrue("the end of a sample is a jump", ended != sampled)

        assertTrue(playback.reload(File("document.opus")))
        val reloaded = playback.state.value.epoch
        assertTrue("a reload is a jump", reloaded != ended)

        playback.seekTo(DURATION_MS)
        playback.pause()
        runCurrent()
        val atEnd = playback.state.value.epoch
        playback.play()
        assertTrue("play from the end starts over", playback.state.value.epoch != atEnd)
        playback.leave()
    }

    @Test fun thePositionIsSavedEveryFiveSecondsAndFinallyOnPauseAndLeave() = runTest {
        val playback = controller()
        assertTrue(playback.open(NOTE, audio, positionMs = 1_000))
        assertEquals(1_000L, playback.state.value.positionMs)

        playback.play()
        assertTrue(platform.focused)
        assertTrue(platform.noisyWatched)
        advanceTimeBy(1_000)
        runCurrent()
        assertTrue(playback.state.value.playing)
        val position = playback.state.value.positionMs
        assertTrue("the position follows playback: $position", position in 1_850L..2_000L)

        // Ticks every 150 ms: the 5 s saves come at 5.1 s and 10.2 s of playback.
        advanceTimeBy(9_300)
        runCurrent()
        assertEquals(listOf(false, false), saves.map { it.final })
        assertEquals(6_100L, saves[0].positionMs)
        assertEquals(11_200L, saves[1].positionMs)

        playback.pause()
        runCurrent()
        assertEquals(Save(NOTE, 11_300, final = true), saves.last())
        assertFalse(platform.focused)
        assertFalse(platform.noisyWatched)
        val count = saves.size
        advanceTimeBy(20_000)
        runCurrent()
        assertEquals("no saves while paused", count, saves.size)

        playback.seekTo(30_000)
        playback.leave()
        assertEquals(Save(NOTE, 30_000, final = true), saves.last())
        assertTrue(players.single().released)
        assertEquals(PlaybackState(), playback.state.value)
    }

    @Test fun focusLossAndUnpluggedHeadphonesPause() = runTest {
        val playback = controller()
        playback.open(NOTE, audio, positionMs = 0)
        playback.play()
        advanceTimeBy(2_000)
        platform.loseFocus()
        runCurrent()
        assertFalse(playback.state.value.playing)
        assertEquals(Save(NOTE, 2_000, final = true), saves.last())

        playback.play()
        advanceTimeBy(1_000)
        platform.unplug()
        runCurrent()
        assertFalse(playback.state.value.playing)
        assertEquals(Save(NOTE, 3_000, final = true), saves.last())
    }

    @Test fun aTransientFocusLossPausesAndTheFocusThatComesBackResumes() = runTest {
        // PlaybackSessionTest on API 34: a SystemUI notification sound took the focus for 1 s while the note played in
        // the background, and the note never played on.
        val playback = controller()
        playback.open(NOTE, audio, positionMs = 0)
        playback.play()
        advanceTimeBy(2_000)
        platform.loseFocusForNow()
        runCurrent()
        assertFalse(playback.state.value.playing)
        assertTrue("the focus request stays", platform.focused)
        assertTrue(platform.noisyWatched)
        assertEquals(Save(NOTE, 2_000, final = true), saves.last())

        advanceTimeBy(5_000)
        assertEquals(2_000L, players.single().positionMs)
        platform.regainFocus()
        runCurrent()
        assertTrue("the focus came back: play on", playback.state.value.playing)
        advanceTimeBy(1_000)
        assertEquals(3_000L, players.single().positionMs)

        // A second transient loss works the same way.
        platform.loseFocusForNow()
        runCurrent()
        assertFalse(playback.state.value.playing)
        platform.regainFocus()
        runCurrent()
        assertTrue(playback.state.value.playing)
    }

    @Test fun aPauseASeekOrUnpluggedHeadphonesDuringATransientLossDoNotResume() = runTest {
        val playback = controller()
        playback.open(NOTE, audio, positionMs = 0)
        val userActions = listOf(
            playback::pause,
            { playback.seekTo(5_000) },
            { playback.skip(10_000) },
            platform::unplug,
        )
        userActions.forEachIndexed { index, act ->
            playback.play()
            advanceTimeBy(1_000)
            platform.loseFocusForNow()
            runCurrent()
            val _ = act()
            runCurrent()
            assertFalse("action $index: the focus is given back", platform.focused)
            platform.regainFocus()
            runCurrent()
            assertFalse("action $index: no resume", playback.state.value.playing)
        }
    }

    @Test fun leavingDuringATransientLossGivesTheFocusBack() = runTest {
        val playback = controller()
        playback.open(NOTE, audio, positionMs = 0)
        playback.play()
        advanceTimeBy(1_000)
        platform.loseFocusForNow()
        runCurrent()
        playback.leave()
        runCurrent()
        assertFalse(platform.focused)
        assertFalse(platform.noisyWatched)
        platform.regainFocus()
        runCurrent()
        assertEquals(PlaybackState(), playback.state.value)
    }

    @Test fun aFocusLossForGoodAfterATransientOneStaysPaused() = runTest {
        val playback = controller()
        playback.open(NOTE, audio, positionMs = 0)
        playback.play()
        advanceTimeBy(1_000)
        platform.loseFocusForNow()
        runCurrent()
        platform.loseFocus()
        runCurrent()
        assertFalse(playback.state.value.playing)
        assertFalse("AUDIOFOCUS_LOSS gives the focus back", platform.focused)
        platform.regainFocus()
        runCurrent()
        assertFalse(playback.state.value.playing)
    }

    @Test fun playDuringATransientLossAsksForTheFocusAgain() = runTest {
        val playback = controller()
        playback.open(NOTE, audio, positionMs = 0)
        playback.play()
        advanceTimeBy(1_000)
        platform.loseFocusForNow()
        runCurrent()
        playback.play()
        runCurrent()
        assertTrue(playback.state.value.playing)
        assertTrue(platform.focused)
        assertEquals("a new request", 2, platform.requests)
        // Its focus change then pauses again, as a fresh request does.
        platform.loseFocus()
        runCurrent()
        assertFalse(playback.state.value.playing)
    }

    @Test fun aSpeakerSampleRestoresThePreviousPosition() = runTest {
        val playback = controller()
        playback.open(NOTE, audio, positionMs = 10_000)

        assertTrue(playback.playRange(NOTE, startMs = 30_000, endMs = 32_000))
        assertTrue(playback.state.value.playing)
        assertTrue(playback.state.value.sample)
        advanceTimeBy(2_200)
        runCurrent()
        assertFalse(playback.state.value.playing)
        assertFalse(playback.state.value.sample)
        assertEquals(10_000L, playback.state.value.positionMs)
        assertTrue("a sample position is never saved", saves.none { it.positionMs >= 30_000 })

        // While playing, the sample returns to the playing position and plays on.
        playback.play()
        advanceTimeBy(1_000)
        playback.playRange(NOTE, startMs = 40_000, endMs = 41_000)
        advanceTimeBy(1_200)
        runCurrent()
        assertTrue(playback.state.value.playing)
        val position = playback.state.value.positionMs
        assertTrue("back at about 11 s: $position", position in 11_000L..11_400L)

        assertFalse("another note", playback.playRange("other", 0, 1_000))
    }

    @Test fun aPauseDuringASampleThatInterruptedPlaybackStaysPaused() = runTest {
        val playback = controller()
        playback.open(NOTE, audio, positionMs = 10_000)

        // Unplugged headphones, a focus loss and the Pause button: each one restores the position and stays paused.
        val interruptions = listOf(platform::unplug, platform::loseFocus, playback::pause)
        interruptions.forEachIndexed { index, interrupt ->
            playback.play()
            advanceTimeBy(1_000)
            // The player's position, not the last 150 ms tick.
            val before = players.single().positionMs
            assertTrue(playback.playRange(NOTE, startMs = 40_000, endMs = 45_000))
            advanceTimeBy(500)
            val _ = interrupt()
            runCurrent()
            val state = playback.state.value
            assertFalse("interruption $index: paused", state.playing)
            assertFalse("interruption $index: no sample", state.sample)
            assertEquals("interruption $index: position from before", before, state.positionMs)
            assertFalse("interruption $index: focus given back", platform.focused)
            assertFalse("interruption $index: noisy not watched", platform.noisyWatched)
            assertEquals(Save(NOTE, before, final = true), saves.last())
            advanceTimeBy(5_000)
            runCurrent()
            assertFalse("interruption $index: still paused", playback.state.value.playing)
        }
    }

    @Test fun leavingDuringASampleSavesThePositionFromBefore() = runTest {
        val playback = controller()
        playback.open(NOTE, audio, positionMs = 5_000)
        playback.playRange(NOTE, startMs = 20_000, endMs = 25_000)
        advanceTimeBy(1_000)
        playback.leave()
        assertEquals(Save(NOTE, 5_000, final = true), saves.single())
    }

    @Test fun stopSampleSilencesActiveSampleAndIgnoresNormalPlayback() = runTest {
        val playback = controller()
        playback.open(NOTE, audio, positionMs = 10_000)
        playback.play()
        advanceTimeBy(500)
        val before = players.single().positionMs

        // Active sample: stopSample silences it, restores position, and leaves the meeting player silent.
        assertTrue(playback.playRange(NOTE, startMs = 30_000, endMs = 35_000))
        advanceTimeBy(300)
        playback.stopSample()
        runCurrent()
        assertFalse(playback.state.value.playing)
        assertFalse(playback.state.value.sample)
        assertEquals(before, playback.state.value.positionMs)
        assertFalse(platform.focused)

        // Another sample can still be played right afterward.
        assertTrue(playback.playRange(NOTE, startMs = 40_000, endMs = 42_000))
        assertTrue(playback.state.value.playing)
        assertTrue(playback.state.value.sample)
        playback.stopSample()
        runCurrent()
        assertFalse(playback.state.value.playing)
        assertFalse(playback.state.value.sample)

        // Normal playback without an active sample: stopSample is a no-op.
        playback.play()
        playback.stopSample()
        runCurrent()
        assertTrue(playback.state.value.playing)
        assertFalse(playback.state.value.sample)
    }

    @Test fun aReplacementPublishesItsNewEpochOnlyAfterPreparationCompletes() = runTest {
        val playback = controller()
        playback.open(NOTE, audio, positionMs = 0)
        val importedEpoch = playback.state.value.epoch
        val gate = CompletableDeferred<Unit>()
        prepareGate = gate
        val replaced = backgroundScope.async { playback.reload(File("document.opus")) }
        runCurrent()
        assertFalse(replaced.isCompleted)
        assertEquals(importedEpoch, playback.state.value.epoch)
        gate.complete(Unit)
        assertTrue(replaced.await())
        assertTrue(playback.state.value.epoch > importedEpoch)
    }

    @Test fun aReplacedDocumentIsPreparedAgainAtTheSamePosition() = runTest {
        val playback = controller()
        playback.open(NOTE, audio, positionMs = 0)
        playback.play()
        advanceTimeBy(3_000)

        val sealed = File("document.opus")
        assertTrue(playback.reload(sealed))
        assertEquals(2, players.size)
        assertTrue(players[0].released)
        assertEquals(sealed, players[1].file)
        assertEquals(3_000L, players[1].positionMs)
        assertTrue("still playing", playback.state.value.playing)
        advanceTimeBy(600)
        runCurrent()
        assertEquals(3_600L, playback.state.value.positionMs)
    }

    @Test fun aNoteLeftWhileItsFileIsPreparedAgainKeepsNoPlayer() = runTest {
        val playback = controller()
        playback.open(NOTE, audio, positionMs = 0)
        playback.play()
        advanceTimeBy(3_000)
        val gate = CompletableDeferred<Unit>()
        prepareGate = gate
        val reloaded = backgroundScope.async { playback.reload(File("document.opus")) }
        runCurrent()

        playback.leave()
        gate.complete(Unit)
        assertFalse(reloaded.await())
        runCurrent()
        assertTrue("the new player is released", players[1].released)
        assertEquals(PlaybackState(), playback.state.value)
        assertFalse(platform.focused)
        assertFalse(platform.noisyWatched)
        assertEquals(Save(NOTE, 3_000, final = true), saves.last())
    }

    @Test fun overlappingOpensOfTwoNotesKeepOnlyTheLastPlayer() = runTest {
        val playback = controller()
        val screenA = Any()
        val screenB = Any()
        val gateA = CompletableDeferred<Unit>()
        prepareGate = gateA
        val openA = backgroundScope.async { playback.open(NOTE, audio, positionMs = 0, owner = screenA) }
        runCurrent()
        // The screen of A goes while its file prepares; then the screen of B opens, and B prepares first.
        playback.leave(screenA)
        val gateB = CompletableDeferred<Unit>()
        prepareGate = gateB
        val openB = backgroundScope.async { playback.open(OTHER, audio, positionMs = 2_000, owner = screenB) }
        runCurrent()
        gateB.complete(Unit)
        assertTrue(openB.await())
        gateA.complete(Unit)
        assertFalse("the overtaken open of A ends without a player", openA.await())

        assertEquals(2, players.size)
        assertTrue("the late player of A is released", players[0].released)
        assertFalse(players[1].released)
        assertEquals(OTHER, playback.state.value.noteId)
        assertEquals(2_000L, playback.state.value.positionMs)
        // The late leave of the cleared screen of A does not touch B.
        playback.leave(screenA)
        assertFalse(players[1].released)
        playback.play()
        assertTrue(playback.state.value.playing)

        // Without a leave between them, the open that came last wins, also when the other one prepares last.
        val gateC = CompletableDeferred<Unit>()
        prepareGate = gateC
        val openC = backgroundScope.async { playback.open(NOTE, audio, positionMs = 0, owner = screenA) }
        runCurrent()
        val gateD = CompletableDeferred<Unit>()
        prepareGate = gateD
        val openD = backgroundScope.async { playback.open(OTHER, audio, positionMs = 0, owner = screenB) }
        runCurrent()
        gateD.complete(Unit)
        gateC.complete(Unit)
        assertTrue(openD.await())
        assertFalse(openC.await())
        assertEquals(4, players.size)
        assertEquals(listOf(true, true, true, false), players.map { it.released })
        assertEquals(OTHER, playback.state.value.noteId)
    }

    @Test fun aSecondScreenOfTheSameNoteKeepsItsPlayerAfterTheFirstLeaves() = runTest {
        val playback = controller()
        val first = Any()
        val second = Any()
        val gate1 = CompletableDeferred<Unit>()
        prepareGate = gate1
        val open1 = backgroundScope.async { playback.open(NOTE, audio, positionMs = 0, owner = first) }
        runCurrent()
        playback.leave(first)
        val gate2 = CompletableDeferred<Unit>()
        prepareGate = gate2
        val open2 = backgroundScope.async { playback.open(NOTE, audio, positionMs = 4_000, owner = second) }
        runCurrent()
        // The first open prepares last: it must not replace the player of the second screen.
        gate2.complete(Unit)
        assertTrue(open2.await())
        gate1.complete(Unit)
        assertFalse(open1.await())
        assertEquals(2, players.size)
        assertTrue("the player of the first open is released", players[0].released)
        assertFalse(players[1].released)

        // The first screen's late leave (its ViewModel was cleared during the open) leaves the second one playing.
        playback.play()
        playback.leave(first)
        runCurrent()
        assertFalse(players[1].released)
        assertTrue(playback.state.value.playing)
        assertEquals(NOTE, playback.state.value.noteId)
        assertTrue("no final save for the screen that is gone", saves.none { it.final })
        assertFalse("only the owner reloads", playback.reload(File("document.opus"), owner = first))
        assertEquals(2, players.size)

        // The same note and file for a third screen keeps the player and moves it to that screen.
        val third = Any()
        assertTrue(playback.open(NOTE, audio, positionMs = 0, owner = third))
        assertEquals(2, players.size)
        playback.leave(second)
        assertFalse(players[1].released)
        playback.leave(third)
        assertTrue(players[1].released)
        assertEquals(PlaybackState(), playback.state.value)
        assertEquals(NOTE, saves.last().noteId)
        assertTrue(saves.last().final)
    }

    @Test fun anOpenOfAnotherNoteDuringAReloadKeepsOnlyTheNewPlayer() = runTest {
        val playback = controller()
        playback.open(NOTE, audio, positionMs = 0)
        playback.play()
        advanceTimeBy(3_000)
        val reloadGate = CompletableDeferred<Unit>()
        prepareGate = reloadGate
        val reloaded = backgroundScope.async { playback.reload(File("document.opus")) }
        runCurrent()
        prepareGate = null
        assertTrue(playback.open(OTHER, audio, positionMs = 0))
        reloadGate.complete(Unit)
        assertFalse(reloaded.await())
        runCurrent()

        assertEquals(3, players.size)
        assertEquals(listOf(true, true, false), players.map { it.released })
        assertEquals(OTHER, playback.state.value.noteId)
        assertFalse("the focus of the first note is given back", platform.focused)
        assertEquals("the position of the first note is saved", Save(NOTE, 3_000, final = true), saves.last())
    }

    /** Review of #40: a leave or another open during a slow speed read leaves no player behind. */
    @Test fun aSlowSpeedReadCreatesNoPlayerForAnOpenThatWasOvertaken() = runTest {
        val playback = controller()
        val slow = CompletableDeferred<Unit>()
        speeds.gate = slow
        val left = backgroundScope.async { playback.open(NOTE, audio, positionMs = 0, owner = "screen A") }
        runCurrent()
        playback.leave("screen A")
        slow.complete(Unit)
        assertFalse(left.await())
        assertTrue("no player was created for the screen that left", players.isEmpty())
        assertEquals(PlaybackState(), playback.state.value)

        val slowAgain = CompletableDeferred<Unit>()
        speeds.gate = slowAgain
        val overtaken = backgroundScope.async { playback.open(NOTE, audio, positionMs = 0) }
        runCurrent()
        speeds.gate = null
        assertTrue(playback.open(OTHER, audio, positionMs = 0))
        slowAgain.complete(Unit)
        assertFalse(overtaken.await())
        assertEquals("only the open that came last has a player", 1, players.size)
        assertFalse(players.single().released)
        assertEquals(OTHER, playback.state.value.noteId)
    }

    /** Review of #40: an error after the file was prepared stops playback, gives back focus and shows the failure. */
    @Test fun aPlayerErrorWhilePlayingStopsAndShowsTheFailure() = runTest {
        val playback = controller()
        playback.open(NOTE, audio, positionMs = 0)
        playback.play()
        advanceTimeBy(4_000)
        players.single().fail()
        runCurrent()

        val state = playback.state.value
        assertTrue(state.failed)
        assertFalse(state.playing)
        assertEquals(NOTE, state.noteId)
        assertTrue("the failed player is released", players.single().released)
        assertFalse(platform.focused)
        assertFalse(platform.noisyWatched)
        assertEquals(Save(NOTE, 4_000, final = true), saves.last())

        // Play does nothing until the note is opened again, which tries again.
        playback.play()
        assertFalse(platform.focused)
        assertTrue(playback.open(NOTE, audio, positionMs = 4_000))
        assertFalse(playback.state.value.failed)
        assertEquals(2, players.size)
    }

    @Test fun aFileThatCannotBePlayedFails() = runTest {
        val playback = controller()
        assertFalse(playback.open(NOTE, File(FakePlayer.BROKEN), positionMs = 0))
        assertTrue(playback.state.value.failed)
        assertTrue(players.single().released)
        playback.play()
        assertFalse(platform.focused)
    }

    private companion object {
        const val NOTE = "note-1"
        const val OTHER = "note-2"
        const val DURATION_MS = 60_000L
    }
}

/** A player whose position advances with the virtual clock while it plays. */
internal class FakePlayer(
    private val clock: () -> Long,
    override val durationMs: Long,
    private val gate: () -> CompletableDeferred<Unit>? = { null },
) : AudioPlayer {
    private var base = 0L
    private var startedAt: Long? = null
    private var completion: (() -> Unit)? = null
    private var error: (() -> Unit)? = null
    var file: File? = null
    var released = false
    var appliedSpeed = 1f

    override val positionMs: Long
        get() = (base + (startedAt?.let { clock() - it } ?: 0L)).coerceAtMost(durationMs)
    override val playing: Boolean get() = startedAt != null

    override suspend fun prepare(file: File) {
        gate()?.await()
        check(file.name != BROKEN) { "Cannot play $file" }
        this.file = file
    }

    override fun play() {
        if (startedAt == null) startedAt = clock()
    }

    override fun pause() {
        base = positionMs
        startedAt = null
    }

    override fun seekTo(positionMs: Long) {
        base = positionMs
        if (startedAt != null) startedAt = clock()
    }

    override fun setSpeed(speed: Float) {
        appliedSpeed = speed
    }

    override fun onCompletion(listener: () -> Unit) {
        completion = listener
    }

    override fun onError(listener: () -> Unit) {
        error = listener
    }

    /** The player fails while it plays: it stops, as ExoPlayer goes IDLE. */
    fun fail() {
        base = positionMs
        startedAt = null
        error?.invoke()
    }

    override fun release() {
        released = true
        startedAt = null
    }

    companion object {
        const val BROKEN = "broken.opus"
    }
}

private class FakePlaybackPlatform : PlaybackPlatform {
    var focused = false
    var noisyWatched = false
    var requests = 0
    private var onChange: ((FocusChange) -> Unit)? = null
    private var onNoisy: (() -> Unit)? = null

    fun loseFocus() = onChange?.invoke(FocusChange.LOST)

    /** AUDIOFOCUS_LOSS_TRANSIENT, or _CAN_DUCK: another app plays for a while, for example a notification sound. */
    fun loseFocusForNow() = onChange?.invoke(FocusChange.LOST_FOR_NOW)

    fun regainFocus() = onChange?.invoke(FocusChange.GAINED)

    fun unplug() = onNoisy?.invoke()

    override fun requestFocus(onChange: (FocusChange) -> Unit): Boolean {
        requests++
        focused = true
        this.onChange = onChange
        return true
    }

    override fun abandonFocus() {
        focused = false
        onChange = null
    }

    override fun watchNoisy(onNoisy: () -> Unit) {
        noisyWatched = true
        this.onNoisy = onNoisy
    }

    override fun unwatchNoisy() {
        noisyWatched = false
        onNoisy = null
    }
}
