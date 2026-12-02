package io.codemyriad.cassini.recorder

import io.codemyriad.cassini.core.recorder.FakeRecorder
import io.codemyriad.cassini.core.recorder.XrecAuth
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * A first binding to a recorder whose recordings already have their transcript on it (D-1248): they are synced, so the
 * first sync does not copy them again (docs/recorder-sync.md, binding step 7).
 */
@RunWith(RobolectricTestRunner::class)
class RecorderBaselineTest {
    @get:Rule val folder = TemporaryFolder()

    private val key = ByteArray(XrecAuth.KEY_BYTES) { it.toByte() }
    private val recorder = FakeRecorder(key = key.copyOf())
    private val radio = FakeRadio(recorder)
    private val library = FakeLibrary()

    @After fun closeLink() = radio.device.close()

    private fun sync() = recorderSync(folder.root, radio, library)

    private fun assertDone(expected: SyncOutcome.Done, actual: SyncOutcome) =
        assertEquals(expected, (actual as? SyncOutcome.Done)?.copy(speed = null) ?: actual)

    @Test fun aFirstBindingDoesNotCopyTheRecordingsThatHaveATranscriptOnTheRecorder() = runBlocking {
        val fresh = FakeRecorder(pairingPin = "123456")
        fresh.files["REC_0001.wav"] = recording(3_000, seed = 1)
        fresh.files["REC_0001.cwx"] = byteArrayOf(1, 2, 3)
        fresh.files["REC_0002.wav"] = recording(3_000, seed = 2)
        fresh.files["rec_0002.CWX"] = byteArrayOf(4, 5, 6)
        val untranscribed = recording(4_000, seed = 3)
        fresh.files["REC_0003.wav"] = untranscribed
        radio.device = fresh
        val (sync, store) = sync()
        assertEquals(BindOutcome.Bound, sync.bind(DEVICE) { "123456" })
        assertTrue(store.read().current!!.baselinePending)

        // Only the recording without a transcript is copied; the others are synced, without a note or a row.
        assertDone(SyncOutcome.Done(1, 0, 0, false), sync.sync())
        assertEquals(setOf("note-1"), library.imported.keys)
        assertArrayEquals(untranscribed, library.imported.getValue("note-1"))
        val state = store.read().current!!
        assertFalse(state.baselinePending)
        assertEquals(
            listOf("REC_0001.wav", "REC_0002.wav"),
            state.recordings.filter { it.recording.baseline }.map { it.recording.name },
        )
        assertEquals(listOf("REC_0003.wav"), RecorderRows.rows(state.recordings, emptyMap()).map { it.name })
        // No transcript of this phone replaces theirs.
        assertArrayEquals(byteArrayOf(1, 2, 3), radio.device.files.getValue("REC_0001.cwx"))

        // A recording made after the binding syncs as usual.
        radio.device.files["REC_0004.wav"] = recording(5_000, seed = 4)
        assertDone(SyncOutcome.Done(1, 0, 0, false), sync.sync())
        assertEquals(setOf("note-1", "note-2"), library.imported.keys)

        // A recording whose transcript left the recorder (the card was wiped, the name reused) is copied again.
        radio.device.files.remove("REC_0001.cwx")
        assertDone(SyncOutcome.Done(1, 0, 0, false), sync.sync())
        val again = store.read().current!!.recordings.single { it.recording.name == "REC_0001.wav" }.recording
        assertEquals("note-3", again.noteId)
        assertFalse(again.baseline)
    }

    @Test fun aBindingToARecorderThePhoneSyncedBeforeKeepsItsRecord() = runBlocking {
        recorder.files["REC_0001.wav"] = recording(3_000, seed = 1)
        val (sync, store) = sync()
        store.bound(key)
        assertDone(SyncOutcome.Done(1, 0, 0, false), sync.sync())
        sync.forget()
        val fresh = FakeRecorder(pairingPin = "123456")
        fresh.files["REC_0002.wav"] = recording(3_000, seed = 2)
        fresh.files["REC_0002.cwx"] = byteArrayOf(1)
        radio.device = fresh
        assertEquals(BindOutcome.Bound, sync.bind(DEVICE) { "123456" })
        assertFalse(store.read().current!!.baselinePending)
    }
}
