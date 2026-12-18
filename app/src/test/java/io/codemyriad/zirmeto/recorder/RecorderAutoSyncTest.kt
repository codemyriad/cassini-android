package io.codemyriad.zirmeto.recorder

import io.codemyriad.zirmeto.core.recorder.CwxSpeaker
import io.codemyriad.zirmeto.core.recorder.CwxTranscript
import io.codemyriad.zirmeto.core.recorder.CwxWord
import io.codemyriad.zirmeto.core.recorder.FakeRecorder
import io.codemyriad.zirmeto.core.recorder.XrecAuth
import io.codemyriad.zirmeto.core.recorder.XrecFailure
import io.codemyriad.zirmeto.testing.NoUncaughtCoroutines
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** "Auto sync": quiet growing waits while the recorder does not answer. */
@RunWith(RobolectricTestRunner::class)
class RecorderAutoSyncTest {
    @get:Rule(order = Int.MIN_VALUE)
    val uncaught = NoUncaughtCoroutines()

    @get:Rule val folder = TemporaryFolder()

    private val key = ByteArray(XrecAuth.KEY_BYTES) { 3 }
    private val radio = FakeRadio(FakeRecorder(key = key.copyOf()))
    private val library = FakeLibrary()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val waits: MutableList<Long> = Collections.synchronizedList(mutableListOf())
    private val proceed = Channel<Unit>(Channel.UNLIMITED)
    private val services = Collections.synchronizedList(mutableListOf<Unit>())

    /** The loop and its syncs write into the temporary folder: they end before JUnit deletes it. */
    @After fun tearDown() {
        runBlocking { scope.coroutineContext.job.cancelAndJoin() }
        radio.device.close()
    }

    private fun start(syncWhileRecording: Boolean = false): RecorderSync {
        val (sync, store) = recorderSync(folder.root, radio, library)
        val runner = RecorderRunner(scope, sync) { services.add(Unit) }
        RecorderAutoSync(scope, store.settings, runner) { delay ->
            waits += delay
            proceed.receive()
        }.start()
        runBlocking {
            store.bound(key)
            store.update { it.copy(autoSync = true, syncWhileRecording = syncWhileRecording) }
        }
        return sync
    }

    @Test fun failedAttemptsWaitLongerAndShowNoServiceUntilFilesMove() = runBlocking {
        radio.reachable = false
        radio.device.files["REC_0001.wav"] = recording(2_000)
        start()
        withTimeout(TIMEOUT_MS) { while (waits.size < 1) delay(10) }
        proceed.send(Unit)
        withTimeout(TIMEOUT_MS) { while (waits.size < 2) delay(10) }
        assertEquals(listOf(AutoSyncBackoff.delayMs(1), AutoSyncBackoff.delayMs(2)), waits.toList())
        assertTrue(services.isEmpty())

        // The recorder is in Bluetooth phone mode now: the attempt downloads, starts the service, and the wait resets.
        radio.reachable = true
        proceed.send(Unit)
        withTimeout(TIMEOUT_MS) { while (waits.size < 3) delay(10) }
        assertEquals(AutoSyncBackoff.INTERVAL_MS, waits[2])
        assertEquals(1, services.size)

        // Nothing new: the sync only checks, shows no notification, and the waits grow.
        proceed.send(Unit)
        withTimeout(TIMEOUT_MS) { while (waits.size < 4) delay(10) }
        proceed.send(Unit)
        withTimeout(TIMEOUT_MS) { while (waits.size < 5) delay(10) }
        assertEquals(listOf(AutoSyncBackoff.delayMs(0, idle = 1), AutoSyncBackoff.delayMs(0, idle = 2)), waits.drop(3))
        assertEquals(1, services.size)
    }

    /** The firmware that syncs while it records, recording REC_0002.wav; REC_0001.wav is finished. */
    private fun recordingNow() {
        radio.device.syncsWhileRecording = true
        radio.device.recording = true
        radio.device.files["REC_0001.wav"] = recording(2_000, seed = 1)
        radio.device.files["REC_0002.wav"] = recording(2_000, seed = 2)
    }

    @Test fun whileTheRecorderRecordsAutoSyncPollsEveryTwoMinutesUntilTheRecordingEnds() = runBlocking {
        recordingNow()
        start(syncWhileRecording = true)
        // The finished recording goes; the active one waits, and the next check comes after 2 minutes.
        withTimeout(TIMEOUT_MS) { while (waits.size < 1) delay(10) }
        assertEquals(listOf("REC_0001.wav"), library.titles.values.toList())
        proceed.send(Unit)
        // Nothing new during the recording: still 2 minutes, no idle doubling.
        withTimeout(TIMEOUT_MS) { while (waits.size < 2) delay(10) }
        assertEquals(listOf(RecordingPoll.INTERVAL_MS, RecordingPoll.INTERVAL_MS), waits.toList())

        // The recording ends: the next check takes its file, and the usual waits come back.
        radio.device.recording = false
        proceed.send(Unit)
        withTimeout(TIMEOUT_MS) { while (waits.size < 3) delay(10) }
        assertEquals(listOf("REC_0001.wav", "REC_0002.wav"), library.titles.values.toList())
        assertEquals(AutoSyncBackoff.INTERVAL_MS, waits[2])
    }

    @Test fun withTheSettingOffARecordingRecorderIsCheckedWithTheUsualGrowingWaits() = runBlocking {
        recordingNow()
        start(syncWhileRecording = false)
        withTimeout(TIMEOUT_MS) { while (waits.size < 1) delay(10) }
        proceed.send(Unit)
        withTimeout(TIMEOUT_MS) { while (waits.size < 2) delay(10) }
        assertEquals(listOf(AutoSyncBackoff.delayMs(0, idle = 1), AutoSyncBackoff.delayMs(0, idle = 2)), waits.toList())
        assertTrue(library.imported.isEmpty())
    }

    @Test fun wakeAttemptRetriesAfterSdpPokeDisconnectAndHoldsServiceUntilRoundTripEnds() = runBlocking {
        // The SDP poke drops the first connection. Only the retry reaches the SPP server.
        val attempts = AtomicInteger()
        val onRetry = object : RecorderRadio by radio {
            override suspend fun open(address: String): RecorderLink {
                if (attempts.incrementAndGet() == 1) throw IOException("No answer")
                return radio.open(address)
            }
        }
        radio.device.files["REC_0001.wav"] = recording(2_000)
        val (sync, store) = recorderSync(folder.root, onRetry, library)
        store.bound(key)
        library.activeCount = 1
        val runner = RecorderRunner(scope, sync) { services.add(Unit) }

        val wake = runner.wakeAttempt(retryDelayMs = 80L, roundTripHoldMs = 5_000L)
        withTimeout(TIMEOUT_MS) { while (library.imported.isEmpty()) delay(10) }
        assertEquals(2, attempts.get())
        assertTrue(runner.serviceActive.value)
        // Once transcription and sidecar upload finish, the foreground service hold releases promptly.
        library.activeCount = 0
        val outcome = withTimeout(TIMEOUT_MS) { wake.await() }
        assertTrue(outcome is SyncOutcome.Done)
        assertEquals(false, runner.serviceActive.value)
        assertEquals(1, services.size)
    }

    @Test fun wakeAttemptQueuesBehindRunningUploadsSyncInsteadOfDroppingAsBusy() = runBlocking {
        radio.device.files["REC_0001.wav"] = recording(2_000, seed = 1)
        val (sync, store) = recorderSync(folder.root, radio, library)
        store.bound(key)
        assertTrue(sync.sync(SyncMode.FULL) is SyncOutcome.Done)

        val transcript = CwxTranscript(
            "One",
            2_000,
            listOf(CwxSpeaker("Ada", 0x679CFF)),
            listOf(CwxWord(0, 400, 0, "Hello")),
        )
        library.ready["note-1"] = RecorderTranscript("v1", transcript)
        val putEntered = CountDownLatch(1)
        val releasePut = CountDownLatch(1)
        radio.device.beforePut = { offset ->
            if (offset == 0L) {
                putEntered.countDown()
                releasePut.await(5, TimeUnit.SECONDS)
            }
        }
        val push = scope.async { sync.sync(SyncMode.UPLOADS) }
        assertTrue(putEntered.await(5, TimeUnit.SECONDS))
        assertTrue(sync.isBusy())
        assertTrue(sync.canAcceptFullSync())

        radio.device.files["REC_0002.wav"] = recording(2_500, seed = 2)
        val runner = RecorderRunner(scope, sync) { services.add(Unit) }
        val wake = runner.wakeAttempt(retryDelayMs = 0L, roundTripHoldMs = 0L)
        withTimeout(TIMEOUT_MS) {
            while (sync.canAcceptFullSync()) delay(5L)
        }
        assertEquals(false, sync.canAcceptFullSync())

        radio.device.beforePut = null
        releasePut.countDown()
        assertTrue(withTimeout(TIMEOUT_MS) { push.await() } is SyncOutcome.Done)
        val outcome = withTimeout(TIMEOUT_MS) { wake.await() } as SyncOutcome.Done
        assertEquals(SyncOutcome.Done(1, 0, 0, false), outcome.copy(speed = null))
        assertEquals(2, library.imported.size)
        assertEquals(1, services.size)
    }

    @Test fun fullAttemptReturnsAtOnceAndHoldsServiceUntilRoundTripTranscriptionEnds() = runBlocking {
        radio.device.files["REC_0001.wav"] = recording(2_000)
        val (sync, store) = recorderSync(folder.root, radio, library)
        store.bound(key)
        library.activeCount = 1
        val runner = RecorderRunner(scope, sync) { services.add(Unit) }

        val run = runner.attempt(SyncMode.FULL, roundTripHoldMs = 5_000L)
        withTimeout(TIMEOUT_MS) { while (library.imported.isEmpty()) delay(10) }
        assertTrue(runner.serviceActive.value)

        // The outcome does not wait for the round trip: Auto sync must be able to poll again meanwhile.
        val outcome = withTimeout(TIMEOUT_MS) { run.await() } as SyncOutcome.Done
        assertEquals(1, outcome.downloaded)
        assertTrue(runner.serviceActive.value)

        library.activeCount = 0
        withTimeout(TIMEOUT_MS) { runner.serviceActive.first { !it } }
        assertEquals(1, services.size)
    }

    @Test fun interruptedDownloadThatMovedBytesRetriesQuicklyThenBacksOffIfGone() = runBlocking {
        val audio = recording(10_000, seed = 9)
        radio.device.files["REC_0001.wav"] = audio
        radio.device.disconnectAtFrame = 3_840L
        start()

        withTimeout(TIMEOUT_MS) { while (waits.size < 1) delay(10) }
        assertEquals(AutoSyncBackoff.RESUME_RETRY_MS, waits[0])

        // If the next retry still cannot reach the recorder, normal backoff applies.
        radio.reachable = false
        proceed.send(Unit)
        withTimeout(TIMEOUT_MS) { while (waits.size < 2) delay(10) }
        assertEquals(AutoSyncBackoff.delayMs(1), waits[1])

        // Once the recorder answers again, the download resumes from the .part file and completes.
        radio.reachable = true
        proceed.send(Unit)
        withTimeout(TIMEOUT_MS) { while (waits.size < 3) delay(10) }
        assertEquals(AutoSyncBackoff.INTERVAL_MS, waits[2])
        assertEquals(listOf("REC_0001.wav"), library.titles.values.toList())
        assertTrue(audio.contentEquals(library.imported.getValue("note-1")))
    }

    @Test fun wakeAttemptResumesAcrossMultipleMidDownloadDisconnectsWhileMakingProgress() = runBlocking {
        val audio = recording(12_000, seed = 11)
        radio.device.files["REC_0001.wav"] = audio
        radio.device.disconnectAtFrame = 3_840L
        val (sync, store) = recorderSync(folder.root, radio, library)
        store.bound(key)
        val runner = RecorderRunner(scope, sync) { services.add(Unit) }

        var armSecondDrop = true
        radio.device.beforeGets = {
            if (armSecondDrop && radio.device.commands.count { it.startsWith("+XREC:GETS,3840,") } == 1) {
                armSecondDrop = false
                radio.device.disconnectAtFrame = 7_680L
            }
        }

        val wake = runner.wakeAttempt(retryDelayMs = 10L, roundTripHoldMs = 0L, resumeDelayMs = 20L)
        val outcome = withTimeout(TIMEOUT_MS) { wake.await() } as SyncOutcome.Done
        assertEquals(1, outcome.downloaded)
        assertTrue(audio.contentEquals(library.imported.getValue("note-1")))
        assertEquals(1, services.size)
        assertEquals(false, runner.serviceActive.value)
    }

    @Test fun wakeAttemptQueuesBehindActiveFullSyncAndHoldsServiceAcrossPostImportLinkDrop() = runBlocking {
        radio.device.files["REC_0001.wav"] = recording(4_000, seed = 1)
        val firstGets = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        // A queued wake can reconnect before activeFull.await() resumes. Arm the fault
        // on the second file's actual connection, before it sends its first frame.
        radio.device.beforeGets = { name ->
            when (name) {
                "REC_0001.wav" -> {
                    firstGets.countDown()
                    releaseFirst.await(5, TimeUnit.SECONDS)
                }
                "REC_0002.wav" -> {
                    radio.device.beforeGets = null
                    radio.device.disconnectAtFrame = 3_840L
                }
            }
        }
        val (sync, store) = recorderSync(folder.root, radio, library)
        store.bound(key)
        val runner = RecorderRunner(scope, sync) { services.add(Unit) }

        val activeFull = runner.attempt(SyncMode.FULL, roundTripHoldMs = 0L)
        assertTrue(firstGets.await(5, TimeUnit.SECONDS))

        // Add REC_0002.wav that disconnects after REC_0001.wav was imported, while transcription is still active.
        val audio2 = recording(10_000, seed = 2)
        radio.device.files["REC_0002.wav"] = audio2
        library.activeCount = 1

        val wake = runner.wakeAttempt(retryDelayMs = 0L, roundTripHoldMs = 5_000L, resumeDelayMs = 0L)
        releaseFirst.countDown()
        assertEquals(1, (withTimeout(TIMEOUT_MS) { activeFull.await() } as SyncOutcome.Done).downloaded)

        withTimeout(TIMEOUT_MS) {
            while (!runner.serviceActive.value || library.imported.isEmpty() || radio.opens < 2) delay(10)
        }
        assertTrue(runner.serviceActive.value)

        library.activeCount = 0
        val wakeOutcome = withTimeout(TIMEOUT_MS) { wake.await() }
        assertTrue(wakeOutcome is SyncOutcome.Failed && wakeOutcome.failure == XrecFailure.DISCONNECTED)
        assertFalse(runner.serviceActive.value)
    }

    @Test fun wakeAttemptDoesNotHoldServiceOnFailedOrUnreachableSyncWithOnlyPendingUploads() = runBlocking {
        radio.device.files["REC_0001.wav"] = recording(2_000, seed = 1)
        val (sync, store) = recorderSync(folder.root, radio, library)
        store.bound(key)
        assertTrue(sync.sync(SyncMode.FULL) is SyncOutcome.Done)

        val transcript = CwxTranscript(
            "One",
            2_000,
            listOf(CwxSpeaker("Ada", 0x679CFF)),
            listOf(CwxWord(0, 400, 0, "Hello")),
        )
        library.ready["note-1"] = RecorderTranscript("v1", transcript)
        library.activeCount = 0
        assertEquals(setOf("note-1"), sync.pendingUploads())

        val runner = RecorderRunner(scope, sync) { services.add(Unit) }

        // Unreachable wake sync with only pendingUploads > 0 must release the FGS immediately instead of holding 30m.
        radio.reachable = false
        val unreachableWake = runner.wakeAttempt(retryDelayMs = 0L, roundTripHoldMs = 60_000L, resumeDelayMs = 0L)
        assertEquals(SyncOutcome.Unreachable, withTimeout(TIMEOUT_MS) { unreachableWake.await() })
        assertFalse(runner.serviceActive.value)

        // Failed(DISCONNECTED) wake sync with only pendingUploads > 0 (and activeTranscriptions == 0) must not hold.
        radio.reachable = true
        radio.device.files["REC_0002.wav"] = recording(4_000, seed = 2)
        radio.device.disconnectAtFrame = 0L
        val failedWake = runner.wakeAttempt(retryDelayMs = 0L, roundTripHoldMs = 60_000L, resumeDelayMs = 0L)
        val failedOutcome = withTimeout(TIMEOUT_MS) { failedWake.await() }
        assertTrue(failedOutcome is SyncOutcome.Failed && failedOutcome.failure == XrecFailure.DISCONNECTED)
        assertFalse(runner.serviceActive.value)
    }

    @Test fun autoSyncWaitsForRadioOnWithoutWaitingOrIncrementingFailures() = runBlocking {
        radio.device.files["REC_0001.wav"] = recording(2_000, seed = 12)
        radio.readiness = RadioReadiness.OFF
        val (sync, store) = recorderSync(folder.root, radio, library)
        val runner = RecorderRunner(scope, sync) { services.add(Unit) }
        val readiness = MutableStateFlow(RadioReadiness.OFF)
        RecorderAutoSync(scope, store.settings, runner, readiness) { delay ->
            waits += delay
            proceed.receive()
        }.start()
        store.bound(key)
        store.update { it.copy(autoSync = true) }

        withTimeout(TIMEOUT_MS) { readiness.subscriptionCount.first { it > 0 } }
        assertTrue(waits.isEmpty())
        assertTrue(library.imported.isEmpty())

        radio.readiness = RadioReadiness.READY
        readiness.value = RadioReadiness.READY
        withTimeout(TIMEOUT_MS) { while (waits.size < 1) delay(10) }
        assertEquals(listOf("REC_0001.wav"), library.titles.values.toList())
        assertEquals(AutoSyncBackoff.INTERVAL_MS, waits[0])
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
    }
}
