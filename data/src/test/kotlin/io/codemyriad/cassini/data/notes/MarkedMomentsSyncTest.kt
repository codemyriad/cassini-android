package io.codemyriad.cassini.data.notes

import android.net.Uri
import io.codemyriad.cassini.core.format.CassiniDocument
import io.codemyriad.cassini.core.format.DocumentState
import io.codemyriad.cassini.core.format.MeetingTime
import io.codemyriad.cassini.core.format.markedMoments
import io.codemyriad.cassini.core.library.JobKind
import io.codemyriad.cassini.core.library.JobState
import io.codemyriad.cassini.data.db.JobEntity
import io.codemyriad.cassini.data.db.offMain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * D116 (D-1290) persistence, concurrency, and staged export tests for marked moments:
 * - Recording -> mark -> seal -> adopt preserves moments in Room and `.opus`.
 * - Additions and removals between seal and adopt, or interleaved with document writes, are never lost or resurrected.
 * - Staged "Save a copy" with a paused job applies all pending metadata edits (title, start time, moments).
 */
@RunWith(RobolectricTestRunner::class)
class MarkedMomentsSyncTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var h: NotesHarness

    private val words = transcript("good morning everyone today we review the quarterly roadmap")
    private val start = "2026-11-23T14:36:00+01:00"

    @Before fun setUp() {
        h = NotesHarness(folder)
    }

    @After fun tearDown() = h.close()

    private suspend fun insertJob(id: String, state: JobState = JobState.PAUSED) =
        h.db.jobs().insert(JobEntity(id, 1, JobKind.TRANSCRIBE_AGAIN, state, enqueuedAt = 1, updatedAt = 1))

    private fun seal(id: String, audio: File, existing: CassiniDocument?) = offMain {
        h.documents.sealBlocking(id, audio, words, "Meeting", JSONObject().put("engine", "test"), existing, emptyMap())
    }

    @Test fun markBetweenSealAndAdoptIsNotLostByAdoption() = runTest {
        val id = "rec-interleave-add"
        h.plainNote(id)
        assertTrue(h.notes.markMoment(id, 1_500L))
        assertTrue(h.row(id).momentsDirty)

        // Seal captures the 1500 ms moment.
        seal(id, File(h.paths.note(id), "capture.opus"), existing = null)

        // User marks a second moment AFTER seal and BEFORE adopt.
        assertTrue(h.notes.markMoment(id, 4_200L))

        assertEquals(AdoptOutcome.Adopted(DocumentState.OK), h.notes.adoptSealed(id))

        val roomMoments = h.db.notes().moments(id).map { it.atMs }
        val fileMoments = h.readFile(id).markedMoments.map { it.atMs }
        assertEquals(listOf(1_500L, 4_200L), roomMoments)
        assertEquals(listOf(1_500L, 4_200L), fileMoments)
        assertFalse(h.row(id).momentsDirty)
    }

    @Test fun removeBetweenSealAndAdoptIsNotResurrectedByAdoption() = runTest {
        val id = "doc-interleave-remove"
        h.documentNote(id, words)
        h.notes.refreshIfStale(id)
        assertTrue(h.notes.markMoment(id, 2_000L))
        h.awaitBackground()
        val firstId = h.db.notes().moments(id).single().id
        assertEquals(listOf(2_000L), h.readFile(id).markedMoments.map { it.atMs })

        insertJob(id, JobState.RUNNING)
        // Seal captures the existing 2000 ms moment.
        seal(id, h.document(id), existing = h.documents.read(id))

        // User removes the moment AFTER seal and BEFORE adopt.
        assertTrue(h.notes.removeMoment(id, firstId))
        assertTrue(h.row(id).momentsDirty)

        assertEquals(AdoptOutcome.Adopted(DocumentState.OK), h.notes.adoptSealed(id))

        assertEquals(emptyList<Long>(), h.db.notes().moments(id).map { it.atMs })
        assertEquals(emptyList<Long>(), h.readFile(id).markedMoments.map { it.atMs })
        assertFalse(h.row(id).momentsDirty)
    }

    @Test fun concurrentMarkAndRemoveAreSerializedWithNoteLockAndNeverOverwritten() = runBlocking {
        val id = "concurrent-doc"
        h.documentNote(id, words)
        h.notes.refreshIfStale(id)
        assertTrue(h.notes.markMoment(id, 1_000L))
        h.awaitBackground()
        val initialId = h.db.notes().moments(id).single().id

        // Hold the note lock to deterministically force markMoment to wait until our document write releases it.
        val lockAcquired = CompletableDeferred<Unit>()
        val releaseLock = CompletableDeferred<Unit>()
        val holder = launch(Dispatchers.IO) {
            h.locks.withNoteLock(id, Dispatchers.IO) {
                lockAcquired.complete(Unit)
                runBlocking { releaseLock.await() }
            }
        }
        withTimeout(EVENT_BOUND_MS) { lockAcquired.await() }

        val markJob = async(Dispatchers.IO) { h.notes.markMoment(id, 5_000L) }
        val removeJob = async(Dispatchers.IO) { h.notes.removeMoment(id, initialId) }
        // Neither mutation can complete while the note lock is held.
        assertFalse(markJob.isCompleted)
        assertFalse(removeJob.isCompleted)

        releaseLock.complete(Unit)
        holder.join()
        assertTrue(withTimeout(EVENT_BOUND_MS) { markJob.await() })
        assertTrue(withTimeout(EVENT_BOUND_MS) { removeJob.await() })

        // Even if a refresh or retitle runs before background persistence, pending moments_dirty protects Room.
        assertEquals(RenameOutcome.Renamed, h.notes.rename(id, "Renamed"))
        assertEquals(EditOutcome.Done(), h.documents.retitle(id))
        h.notes.refreshIfStale(id)
        h.awaitBackground()
        h.documents.writeDirtyMoments()

        assertEquals(listOf(5_000L), h.db.notes().moments(id).map { it.atMs })
        assertEquals(listOf(5_000L), h.readFile(id).markedMoments.map { it.atMs })
        assertFalse(h.row(id).momentsDirty)
    }

    @Test fun writeDirtyMomentsFlushesPendingEditsAndRefreshPreservesThem() = runTest {
        val id = "dirty-flush"
        h.documentNote(id, words)
        h.notes.refreshIfStale(id)
        insertJob(id, JobState.PAUSED)

        // With a paused job, markMoment stays dirty in Room only.
        assertTrue(h.notes.markMoment(id, 3_000L))
        h.awaitBackground()
        assertTrue(h.row(id).momentsDirty)
        assertEquals(emptyList<Long>(), h.readFile(id).markedMoments.map { it.atMs })

        // Force cache invalidation and refresh: Room's dirty moment must NOT be wiped by the file's empty list.
        h.db.notes().update(h.row(id).copy(documentSignature = null))
        h.notes.refreshIfStale(id)
        assertEquals(listOf(3_000L), h.db.notes().moments(id).map { it.atMs })
        assertTrue(h.row(id).momentsDirty)

        // Once the job ends, startup's writeDirtyMoments persists the pending edit to the document.
        h.db.jobs().delete(id)
        assertEquals(listOf(id), h.documents.writeDirtyMoments())
        assertEquals(listOf(3_000L), h.readFile(id).markedMoments.map { it.atMs })
        assertFalse(h.row(id).momentsDirty)
        assertEquals(emptyList<String>(), h.documents.writeDirtyMoments())
    }

    @Test fun exportCopyWithPausedJobAppliesPendingStartTitleAndMomentsTogether() = runTest {
        val id = "paused-export-add"
        h.documentNote(id, words)
        h.notes.refreshIfStale(id)
        insertJob(id, JobState.PAUSED)

        assertEquals(RenameOutcome.Renamed, h.notes.rename(id, "Quarterly review"))
        assertTrue(h.notes.setStartedAt(id, start))
        assertTrue(h.notes.markMoment(id, 2_500L))
        h.awaitBackground()

        val source = h.document(id)
        val originalBytes = source.readBytes()
        assertEquals(emptyList<Long>(), h.readFile(id).markedMoments.map { it.atMs })

        val copy = File(folder.newFolder("export-add"), "copy.opus")
        assertTrue(h.documents.exportCopy(id, Uri.fromFile(copy)) is ExportOutcome.Saved)

        val exported = CassiniDocument.read(copy)
        assertEquals(DocumentState.OK, exported.documentState)
        assertEquals("Quarterly review", exported.title)
        assertEquals(MeetingTime(MeetingTime.STARTED, start), exported.meetingTime)
        assertEquals(listOf(2_500L), exported.markedMoments.map { it.atMs })
        assertArrayEquals("canonical source must remain untouched", originalBytes, source.readBytes())
        assertFalse("staging directory is cleaned up", h.paths.exports.exists())
    }

    @Test fun exportCopyWithPausedJobOmitsRemovedMomentAlongsidePendingStart() = runTest {
        val id = "paused-export-remove"
        h.documentNote(id, words)
        h.notes.refreshIfStale(id)
        assertTrue(h.notes.markMoment(id, 1_800L))
        h.awaitBackground()
        val momentId = h.db.notes().moments(id).single().id
        assertEquals(listOf(1_800L), h.readFile(id).markedMoments.map { it.atMs })

        insertJob(id, JobState.PAUSED)
        assertTrue(h.notes.setStartedAt(id, start))
        assertTrue(h.notes.removeMoment(id, momentId))
        h.awaitBackground()

        val source = h.document(id)
        val originalBytes = source.readBytes()

        val copy = File(folder.newFolder("export-remove"), "copy.opus")
        assertTrue(h.documents.exportCopy(id, Uri.fromFile(copy)) is ExportOutcome.Saved)

        val exported = CassiniDocument.read(copy)
        assertEquals(DocumentState.OK, exported.documentState)
        assertEquals(MeetingTime(MeetingTime.STARTED, start), exported.meetingTime)
        assertEquals(emptyList<Long>(), exported.markedMoments.map { it.atMs })
        assertArrayEquals("canonical source must remain untouched", originalBytes, source.readBytes())
        assertEquals(listOf(1_800L), h.readFile(id).markedMoments.map { it.atMs })
    }

    private companion object {
        const val EVENT_BOUND_MS = 5_000L
    }
}
