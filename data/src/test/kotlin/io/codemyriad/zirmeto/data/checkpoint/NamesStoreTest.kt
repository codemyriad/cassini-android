package io.codemyriad.zirmeto.data.checkpoint

import io.codemyriad.zirmeto.core.checkpoint.CheckpointNames
import io.codemyriad.zirmeto.core.library.JobKind
import io.codemyriad.zirmeto.core.library.JobState
import io.codemyriad.zirmeto.core.speakers.Match
import io.codemyriad.zirmeto.data.NoteLocks
import io.codemyriad.zirmeto.data.db.JobEntity
import io.codemyriad.zirmeto.data.db.offMain
import io.codemyriad.zirmeto.data.notes.NotesHarness
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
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
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** The draft names owner (architecture 3.6): one AtomicReference per note, reducers only, the latest value on disk. */
@RunWith(RobolectricTestRunner::class)
class NamesStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var h: NotesHarness
    private lateinit var repo: CheckpointRepository
    private val id = noteId(1)

    @Before fun setUp() = runTest {
        h = NotesHarness(folder)
        repo = CheckpointRepository(h.db, h.paths, h.dispatchers, h.locks)
        h.plainNote(id)
        h.db.jobs().insert(
            JobEntity(
                noteId = id,
                seq = 1,
                kind = JobKind.TRANSCRIBE,
                state = JobState.RUNNING,
                enqueuedAt = 1,
                updatedAt = 1,
            ),
        )
    }

    @After fun tearDown() = h.close()

    private val namesFile get() = File(h.paths.work(id), "names.json")

    /** A new repository over the same files: the in-memory names of the earlier process are gone. */
    private fun restarted() = CheckpointRepository(h.db, h.paths, h.dispatchers, h.locks)

    @Test fun aSheetSaveNeedsItsOriginalJobAndCannotRecreateAdoptedNames() = runTest {
        val store = repo.names
        val generation = checkNotNull(store.observeDraft(id).first().generation)
        assertNull(store.mutateForJob(id, 2, generation, { true }) { error("different job") })
        assertNull(store.mutateForJob(id, 1, generation, { false }) { error("naming closed") })
        assertFalse(namesFile.exists())
        val accepted = store.mutateForJob(id, 1, generation, { true }) { names ->
            names.rename("S1", "Luca").remember("S1", "", 0).confirm("S2", "v2", "Ada", 0, 1f)
        }
        assertEquals(mapOf("S1" to "Luca", "S2" to "Ada"), accepted?.labels)
        assertEquals(mapOf("S1" to "", "S2" to "v2"), accepted?.remembered)
        assertEquals(accepted, restarted().names.current(id))
        h.db.jobs().delete(id)
        store.release(id)
        h.paths.work(id).deleteRecursively()
        assertNull(store.mutateForJob(id, 1, generation, { true }) { error("job finished") })
        assertFalse(namesFile.exists())
        assertTrue(store.current(id).labels.isEmpty())
    }

    @Test fun aDiscardedDraftCannotWriteIntoAnEmptyReplacementWithTheSameEnqueueTime() = runTest {
        val store = repo.names
        val before = store.observeDraft(id).first()
        val old = checkNotNull(before.generation)
        assertEquals(NamesStore.EMPTY, before.names)
        // A rejected precompute checkpoint starts a fresh decode under the same job row.
        repo.discard(id)
        assertNull(store.mutateForJob(id, 1, old, { true }) { error("released draft") })
        assertFalse(h.paths.work(id).exists())

        val after = store.observeDraft(id).first()
        val current = checkNotNull(after.generation)
        assertEquals(before.names, after.names)
        assertTrue(old != current)
        assertNull(store.mutateForJob(id, 1, old, { true }) { error("replacement draft") })
        assertFalse(h.paths.work(id).exists())
        val saved = store.mutateForJob(id, 1, current, { true }) { it.rename("S1", "Ada") }
        assertEquals(mapOf("S1" to "Ada"), saved?.labels)
        assertEquals(saved, restarted().names.current(id))
    }

    @Test fun aRestoredSheetCanSaveTheSameWorkAcrossProcessRestartsAndNamesWrites() = runTest {
        offMain { repo.openWorkBlocking(id) }
        val generation = checkNotNull(repo.names.observeDraft(id).first().generation)
        // The user has typed a label but has never saved a name in this work directory.
        assertFalse(namesFile.exists())
        val restored = restarted().names
        assertEquals(generation, restored.observeDraft(id).first().generation)
        val first = restored.mutateForJob(id, 1, generation, { true }) { it.rename("S1", "Ada") }
        assertEquals("Ada", first?.labels?.get("S1"))
        restored.mutate(id) { it.rename("S2", "Vera") }
        val next = restarted()
        val afterWrites = next.names.observeDraft(id).first()
        assertEquals(generation, afterWrites.generation)
        assertEquals(mapOf("S1" to "Ada", "S2" to "Vera"), afterWrites.names.labels)

        next.discard(id)
        offMain { next.openWorkBlocking(id) }
        val replacement = restarted().names
        val fresh = replacement.observeDraft(id).first()
        assertTrue(generation != fresh.generation)
        assertNull(replacement.mutateForJob(id, 1, generation, { true }) { error("different work") })
        assertFalse(namesFile.exists())
    }

    @Test fun observingBeforeWorkStartsStillBindsTheGenerationWhenTheJobOpensIt() = runTest {
        val early = checkNotNull(repo.names.observeDraft(id).first().generation)
        assertFalse(h.paths.work(id).exists())
        offMain { repo.openWorkBlocking(id) }
        assertEquals(early, restarted().names.observeDraft(id).first().generation)
    }

    @Test fun aDamagedBindingDoesNotAuthorizeAnOldSheetOrLoseTheSavedLabels() = runTest {
        val generation = checkNotNull(repo.names.observeDraft(id).first().generation)
        repo.names.mutate(id) { it.rename("S1", "Ada") }
        assertEquals(generation, restarted().names.observeDraft(id).first().generation)
        val marker = File(h.paths.work(id), WorkFiles.NAMES_ID)
        for (invalid in listOf("{", """{"id":"invalid"}""")) {
            marker.writeText(invalid)
            val recovered = restarted().names
            val draft = recovered.observeDraft(id).first()
            assertTrue(draft.generation != generation)
            assertEquals("Ada", draft.names.labels["S1"])
            assertNull(recovered.mutateForJob(id, 1, generation, { true }) { error("missing identity") })
            assertEquals(draft, restarted().names.observeDraft(id).first())
        }
    }

    @Test fun aFailedSheetWriteKeepsTheLastFileAndTheSameEditCanBeRetried() = runTest {
        val store = repo.names
        val generation = checkNotNull(store.observeDraft(id).first().generation)
        suspend fun save(name: String) = store.mutateForJob(id, 1, generation, { true }) { it.rename("S1", name) }
        assertEquals("Ada", save("Ada")?.labels?.get("S1"))
        val original = namesFile.readText()
        // AtomicFile cannot open its temporary file when that path is a directory.
        val blocker = File(namesFile.path + ".new")
        assertTrue(blocker.mkdir())
        assertNull(save("Luca"))
        assertEquals(original, namesFile.readText())
        assertTrue(blocker.delete())
        assertEquals("Luca", save("Luca")?.labels?.get("S1"))
        assertEquals("Luca", restarted().names.current(id).labels["S1"])
    }

    @Test fun attributionCannotTakeTheNoteLockDuringASheetEdit() = runTest {
        val store = repo.names
        val generation = checkNotNull(store.observeDraft(id).first().generation)
        val saved = store.mutateForJob(id, 1, generation, { true }) { names ->
            // Probe from a different thread because the note lock is reentrant.
            val acquired = offMain {
                val lock = h.locks.lockFor(id)
                lock.tryLock().also { if (it) lock.unlock() }
            }
            assertFalse("Attribution must wait for the complete edit", acquired)
            names.rename("S1", "Ada").remember("S1", "", 0)
        }
        val snapshot = offMain { h.locks.withNoteLockBlocking(id) { store.currentBlocking(id) } }
        assertEquals("Ada", snapshot.labels["S1"])
        assertEquals("", snapshot.remembered["S1"])
        assertEquals(saved, snapshot)
    }

    @Test fun namesWithoutTheNewMembersLoadAsEmpty() = runTest {
        // names.json as 0.1.0 wrote it: no live, no rejected.
        namesFile.apply { parentFile!!.mkdirs() }.writeText(
            """{"labels":{"S1":"Anna"},"merges":{"S3":"S2"},"remembered":{"S1":""},"automatic":{},"generation":4}""",
        )

        val names = repo.draftNames(id).current()
        assertEquals(mapOf("S1" to "Anna"), names.labels)
        assertEquals(mapOf("S3" to "S2"), names.merges)
        assertEquals(mapOf("S1" to ""), names.remembered)
        assertEquals(4L, names.generation)
        assertTrue(names.live.isEmpty() && names.rejected.isEmpty())

        // A change that leaves them empty does not write them.
        repo.draftNames(id).mutate { it.rename("S2", "Bruno") }
        val json = JSONObject(namesFile.readText())
        assertFalse(json.has("live") || json.has("rejected"))
        assertEquals("Bruno", json.getJSONObject("labels").getString("S2"))
    }

    @Test fun namesWithTheNewMembersRoundTrip() = runTest {
        repo.draftNames(id).mutate { names ->
            names.confirm("S1", "voice-anna", "Anna", 2, 0.81f)
                .applyLive(mapOf("S2" to Match("voice-luca", 0.62f, Match.State.SUGGESTED)), emptyMap())
                .reject("S3", "voice-marta")
        }
        val json = JSONObject(namesFile.readText())
        assertTrue(json.has("live") && json.has("rejected"))

        val reloaded = restarted().draftNames(id).current()
        assertEquals(Match("voice-anna", 0.81f, Match.State.CONFIRMED), reloaded.live["S1"])
        assertEquals(Match("voice-luca", 0.62f, Match.State.SUGGESTED), reloaded.live["S2"])
        assertEquals(setOf("voice-marta"), reloaded.rejected["S3"])
        assertEquals(mapOf("S1" to "voice-anna"), reloaded.remembered)
    }

    @Test fun namesAreLoadedOncePerProcess() = runTest {
        repo.draftNames(id).mutate { it.rename("S1", "Anna") }
        // Someone else writes the file: the owner keeps its value and the next write restores it.
        namesFile.writeText("""{"labels":{"S1":"Other"},"merges":{}}""")
        assertEquals("Anna", repo.draftNames(id).current().labels["S1"])

        repo.release(id)
        assertEquals("Other", repo.draftNames(id).current().labels["S1"])
    }

    @Test fun aChangeAfterAdoptDoesNotCreateWork() = runTest {
        repo.draftNames(id).mutate { it.rename("S1", "Anna") }
        // Adopt removed the job and deleted work/; a late change from the screen stays in memory only.
        h.db.jobs().delete(id)
        h.paths.work(id).deleteRecursively()

        val names = repo.draftNames(id).mutate { it.rename("S2", "Bruno") }

        assertEquals("Bruno", names.labels["S2"])
        assertFalse(h.paths.work(id).exists())
    }

    @Test fun observersSeeEveryWrite() = runTest {
        val draft = repo.draftNames(id)
        assertEquals(NamesStore.EMPTY, draft.observe().first())
        draft.mutate { it.rename("S1", "Anna") }
        assertEquals("Anna", draft.observe().first().labels["S1"])
    }

    @Test fun anObserverKeepsGettingValuesAfterRelease() = runTest {
        val draft = repo.draftNames(id)
        draft.mutate { it.rename("S1", "Anna") }
        val subscribed = CompletableDeferred<Unit>()
        val seen = async(Dispatchers.Default) {
            draft.observe()
                .onEach { if (it.labels["S1"] == "Anna") subscribed.complete(Unit) }
                .first { it.labels["S1"] == "Bruno" }
        }
        subscribed.await()

        repo.discard(id) // "Start over": the old draft is gone, the job row stays.
        draft.mutate { it.rename("S1", "Bruno") }

        assertEquals(mapOf("S1" to "Bruno"), seen.await().labels)
    }

    @Test fun aChangeToAReleasedDraftIsNotWritten() = runTest {
        repo.draftNames(id).mutate { it.rename("S1", "Anna") }

        // The release comes between the change in memory and the file write.
        repo.draftNames(id).mutate { names ->
            repo.names.releaseBlocking(id)
            names.rename("S1", "Bruno")
        }

        assertEquals("Anna", JSONObject(namesFile.readText()).getJSONObject("labels").getString("S1"))
        assertEquals("Anna", repo.draftNames(id).current().labels["S1"])
    }

    @Test fun mutateAllReachesOpenAndSavedDrafts() = runTest {
        val other = noteId(2)
        h.plainNote(other)
        File(h.paths.work(other), "names.json").apply { parentFile!!.mkdirs() }.writeText(
            """{"labels":{},"merges":{},"remembered":{"S1":"voice-anna"},"automatic":{},"generation":1}""",
        )
        repo.draftNames(id).mutate { it.remember("S1", "voice-anna", 1) }

        val changed = repo.names.mutateAll { names ->
            names.copy(remembered = names.remembered.filterValues { it != "voice-anna" })
        }

        assertEquals(listOf(id, other).sorted(), changed)
        assertTrue(repo.draftNames(id).current().remembered.isEmpty())
        val onDisk = CheckpointNames.decode(JSONObject(File(h.paths.work(other), "names.json").readText()))
        assertTrue(onDisk.remembered.isEmpty())
    }

    /**
     * The writes run in another order than the changes: the job changed the names first but writes last. The file
     * must still hold the UI's later change, so the writer stores the current value, not its own result.
     */
    @Test fun aLateWriteNeverStoresAnOlderValue() {
        val writeAttempted = CountDownLatch(1)
        val observed = object : ReentrantLock() {
            override fun lock() {
                if (isLocked && !isHeldByCurrentThread) writeAttempted.countDown()
                super.lock()
            }
        }
        val locks = NoteLocks(observed)
        repo = CheckpointRepository(h.db, h.paths, h.dispatchers, locks)
        val draft = repo.draftNames(id)
        offMain { draft.currentBlocking() }
        val lock = locks.lockFor(id)
        val pool = Executors.newFixedThreadPool(2)
        val holder: Future<Future<CheckpointNames>> = pool.submit(
            Callable {
                lock.withLock {
                    // The job changes the names, then waits for the lock to write.
                    val job = pool.submit(Callable { draft.mutateBlocking { it.rename("S1", "Anna") } })
                    assertTrue("the older mutation reached its write lock", writeAttempted.await(1, TimeUnit.MINUTES))
                    // Meanwhile the UI changes them and writes first (this thread holds the lock already).
                    draft.mutateBlocking { it.rename("S2", "Bruno") }
                    job
                }
            },
        )
        try {
            holder.get(1, TimeUnit.MINUTES).get(1, TimeUnit.MINUTES)
        } finally {
            pool.shutdownNow()
            assertTrue("the test workers finished", pool.awaitTermination(1, TimeUnit.MINUTES))
        }

        val onDisk = CheckpointNames.decode(JSONObject(namesFile.readText()))
        assertEquals(mapOf("S1" to "Anna", "S2" to "Bruno"), onDisk.labels)
    }

    /**
     * The UI confirms speakers while the job applies live matches, on two threads, 1000 times each. No confirmation
     * is lost in memory or on disk, and the file holds the final value.
     */
    @Test fun concurrentChangesLoseNothing() {
        val iterations = 1_000
        val draft = repo.draftNames(id)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        val ui = pool.submit {
            start.await()
            repeat(iterations) { i ->
                draft.mutateBlocking { it.confirm("ui$i", "voice-$i", "Name $i", 0, 0.9f) }
            }
        }
        val job = pool.submit {
            start.await()
            repeat(iterations) { i ->
                val match = Match("auto-$i", 0.8f, Match.State.AUTO)
                draft.mutateBlocking { it.applyLive(mapOf("job$i" to match), mapOf("auto-$i" to "Auto $i")) }
            }
        }
        start.countDown()
        ui.get(2, TimeUnit.MINUTES)
        job.get(2, TimeUnit.MINUTES)
        pool.shutdown()

        val final = offMain { draft.currentBlocking() }
        repeat(iterations) { i ->
            assertEquals("Name $i", final.labels["ui$i"])
            assertEquals(Match("voice-$i", 0.9f, Match.State.CONFIRMED), final.live["ui$i"])
            assertEquals("voice-$i", final.remembered["ui$i"])
        }
        // Each live round replaces the open speakers' matches: only the last one is left.
        val open = final.live.filterValues { it.state == Match.State.AUTO }
        assertEquals(mapOf("job${iterations - 1}" to Match("auto-${iterations - 1}", 0.8f, Match.State.AUTO)), open)
        assertEquals(final, CheckpointNames.decode(JSONObject(namesFile.readText())))
        assertEquals(final, restarted().let { offMain { it.draftNames(id).currentBlocking() } })
    }
}
