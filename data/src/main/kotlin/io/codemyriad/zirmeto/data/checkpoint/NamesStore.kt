package io.codemyriad.zirmeto.data.checkpoint

import android.util.Log
import androidx.annotation.WorkerThread
import io.codemyriad.zirmeto.core.checkpoint.CheckpointNames
import io.codemyriad.zirmeto.data.AppPaths
import io.codemyriad.zirmeto.data.NoteIds
import io.codemyriad.zirmeto.data.NoteLocks
import io.codemyriad.zirmeto.data.Threads
import io.codemyriad.zirmeto.data.ZirmetoDispatchers
import io.codemyriad.zirmeto.data.db.JobDao
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.withLock

/** An empty draft can replace another empty draft. The generation belongs only to the open work directory. */
data class DraftNamesState(val names: CheckpointNames, val generation: String?)

/**
 * The one owner of the draft speaker state of every running or paused note (docs/architecture.md, section 3.6).
 *
 * Each note that is open in this process has one [AtomicReference] of [CheckpointNames], loaded from
 * `work/names.json` the first time it is needed and then kept for the life of the process. Every change, from the UI
 * or from the job, is [AtomicReference.updateAndGet] with a pure reducer of [CheckpointNames] (`confirm`, `reject`,
 * `rename`, `merge`, `remember`, `applyLive`), so no change is lost when two threads change the names at the same
 * time. The file write that follows takes the note's lock and writes the value the reference holds at that moment,
 * never a value a caller read earlier, so the last write always holds the latest state.
 *
 * A reducer can run more than once (a compare-and-set retry), so it must be pure.
 *
 * `names.json` is written only while the note has a job row or a `work/` directory: every work directory is created
 * after its job row (architecture 5.3), so a late UI change after adopt never creates a stray `work/`.
 */
// One owner with an entry point per kind of caller (blocking, suspend, observe, all drafts); each is a few lines.
@Suppress("TooManyFunctions")
class NamesStore internal constructor(
    private val paths: AppPaths,
    private val dispatchers: ZirmetoDispatchers,
    private val locks: NoteLocks,
    private val jobs: JobDao,
) {
    private class Entry(initial: CheckpointNames, priorId: String?) {
        val ref = AtomicReference(initial)
        val generation = priorId ?: UUID.randomUUID().toString()
        private var bound = priorId != null

        /** Called under the note lock. An observer alone must never create a work directory. */
        fun bind(work: File) {
            if (bound || !work.isDirectory) return
            try {
                WorkFiles.write(File(work, WorkFiles.NAMES_ID), JSONObject().put("id", generation))
                bound = true
            } catch (error: IOException) {
                // Keep the open sheet usable in this process. A later write retries the binding.
                Log.w(NAMES_TAG, "Cannot persist the identity of the speaker draft", error)
            }
        }
    }

    private val open = ConcurrentHashMap<String, Entry>()

    /** One flow per note for the life of the process: a collector keeps getting values after [release]. */
    private val states = ConcurrentHashMap<String, MutableStateFlow<DraftNamesState>>()

    /** The current draft names of [noteId], loading `names.json` once per process. */
    @WorkerThread
    fun currentBlocking(noteId: String): CheckpointNames {
        Threads.assertOffMain("NamesStore.currentBlocking")
        return entry(noteId).ref.get()
    }

    suspend fun current(noteId: String): CheckpointNames = withContext(dispatchers.io) { entry(noteId).ref.get() }

    /** The draft names of [noteId] after every write; the first value is the current one. */
    fun observe(noteId: String): Flow<CheckpointNames> = observeDraft(noteId).map { it.names }.distinctUntilChanged()

    /** Emit even a same-job restart whose names happen to be identical. */
    fun observeDraft(noteId: String): Flow<DraftNamesState> = flow {
        entry(noteId)
        emitAll(stateOf(noteId))
    }.flowOn(dispatchers.io)

    /**
     * Applies [reducer] to the draft names of [noteId] and writes the result to `names.json`. Returns the value the
     * reducer produced. For the inference thread.
     */
    @WorkerThread
    fun mutateBlocking(noteId: String, reducer: (CheckpointNames) -> CheckpointNames): CheckpointNames {
        Threads.assertOffMain("NamesStore.mutateBlocking")
        return mutateNow(noteId, reducer)
    }

    /**
     * A form may outlive its work directory, including a restart during the same job. Validate the original
     * entry under the lock shared with discard and the final attribution snapshot. Only confirm a durable save.
     */
    suspend fun mutateForJob(
        noteId: String,
        enqueuedAt: Long,
        generation: String,
        namingOpen: () -> Boolean,
        reducer: (CheckpointNames) -> CheckpointNames,
    ): CheckpointNames? = locks.withNoteLock(noteId, dispatchers.io) {
        val entry = open[noteId]?.takeIf { it.generation == generation } ?: return@withNoteLock null
        if (jobs.jobBlocking(noteId)?.enqueuedAt != enqueuedAt || !namingOpen()) return@withNoteLock null
        val updated = entry.ref.updateAndGet(reducer)
        updated.takeIf { publishLocked(noteId, entry) }
    }

    /** [mutateBlocking] for coroutine callers: the same lock, taken on the IO dispatcher. */
    suspend fun mutate(noteId: String, reducer: (CheckpointNames) -> CheckpointNames): CheckpointNames =
        withContext(dispatchers.io) { mutateNow(noteId, reducer) }

    /**
     * Applies [reducer] to every draft: the notes open in memory and every `names.json` on disk. For "Forget" and
     * "Forget everyone", which scrub voices from every draft. Returns the note ids it changed.
     */
    suspend fun mutateAll(reducer: (CheckpointNames) -> CheckpointNames): List<String> =
        mutateAllCapturing(reducer).keys.toList()

    /**
     * Like [mutateAll], returning the snapshot of each changed draft before [reducer] ran (for Undo of a scrubbed
     * voice).
     */
    suspend fun mutateAllCapturing(reducer: (CheckpointNames) -> CheckpointNames): Map<String, CheckpointNames> =
        withContext(dispatchers.io) {
            val onDisk = paths.notes.listFiles().orEmpty()
                .filter { NoteIds.isValid(it.name) && WorkFiles.exists(File(paths.work(it.name), WorkFiles.NAMES)) }
                .map { it.name }
            buildMap {
                for (id in (open.keys + onDisk).toSortedSet()) {
                    val before = entry(id).ref.get()
                    if (mutateNow(id, reducer) != before) put(id, before)
                }
            }
        }

    /**
     * Forgets the in-memory names of [noteId], so the next use reads `names.json` again. Called after adopt, on purge
     * and when the work directory is discarded, so a later job of the same note starts from what is on disk. Observers
     * get [EMPTY]: the draft they showed is gone. It takes the note's lock on the IO dispatcher, because the inference
     * thread can hold that lock for a long time (a seal).
     */
    suspend fun release(noteId: String) = locks.withNoteLock(noteId, dispatchers.io) { releaseLocked(noteId) }

    /** [release] for a worker thread. */
    @WorkerThread
    fun releaseBlocking(noteId: String) = locks.withNoteLockBlocking(noteId) { releaseLocked(noteId) }

    /** [release] for a caller that holds the note's lock already. */
    internal fun releaseLocked(noteId: String) {
        check(locks.lockFor(noteId).isHeldByCurrentThread) { "The lock of $noteId is not held" }
        open.remove(noteId)
        states[noteId]?.value = DraftNamesState(EMPTY, null)
    }

    /** A Note screen can start observing before the worker opens its directory. */
    internal fun bindWorkLocked(noteId: String, work: File) {
        open[noteId]?.bind(work)
    }

    private fun mutateNow(noteId: String, reducer: (CheckpointNames) -> CheckpointNames): CheckpointNames {
        val entry = entry(noteId)
        val result = entry.ref.updateAndGet(reducer)
        locks.lockFor(noteId).withLock {
            if (open[noteId] === entry) publishLocked(noteId, entry)
        }
        return result
    }

    /** Read inside the lock. A later change that already wrote must never be overwritten by an older value. */
    private fun publishLocked(noteId: String, entry: Entry): Boolean {
        val latest = entry.ref.get()
        val written = writable(noteId) && try {
            val work = paths.work(noteId)
            WorkFiles.write(File(work, WorkFiles.NAMES), CheckpointNames.encode(latest))
            entry.bind(work)
            true
        } catch (error: IOException) {
            // The value in memory stays the truth. A form can retry without losing the text.
            Log.w(NAMES_TAG, "Cannot write the draft names of $noteId", error)
            false
        }
        stateOf(noteId).value = DraftNamesState(latest, entry.generation)
        return written
    }

    private fun stateOf(noteId: String): MutableStateFlow<DraftNamesState> =
        states.computeIfAbsent(noteId) { MutableStateFlow(DraftNamesState(EMPTY, null)) }

    /** Every work directory is created after its job row (architecture 5.3). */
    private fun writable(noteId: String): Boolean =
        paths.work(noteId).isDirectory || (paths.note(noteId).isDirectory && jobs.jobBlocking(noteId) != null)

    private fun entry(noteId: String): Entry {
        require(NoteIds.isValid(noteId)) { "Not a note id: $noteId" }
        open[noteId]?.let { return it }
        val work = paths.work(noteId)
        return locks.lockFor(noteId).withLock {
            open.getOrPut(noteId) {
                val names = readNames(File(work, WorkFiles.NAMES), noteId)
                Entry(names, readDraftId(work)).also {
                    it.bind(work)
                    stateOf(noteId).value = DraftNamesState(names, it.generation)
                }
            }
        }
    }

    companion object {
        /** The names of a draft that nobody has named yet. */
        val EMPTY = CheckpointNames(labels = emptyMap(), merges = emptyMap())
    }
}

/** A missing or invalid ID cannot authorize a sheet from a previous process. */
private fun readDraftId(work: File): String? {
    val file = File(work, WorkFiles.NAMES_ID)
    if (!WorkFiles.exists(file)) return null
    return try {
        val id = JSONObject(WorkFiles.read(file)).getString("id")
        id.takeIf { UUID.fromString(it).toString() == it }
    } catch (error: IOException) {
        Log.w(NAMES_TAG, "Cannot read the identity of the speaker draft", error)
        null
    } catch (_: JSONException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}

/** `names.json` at [file]; a missing or unreadable file reads as [NamesStore.EMPTY] (the next write replaces it). */
private fun readNames(file: File, noteId: String): CheckpointNames {
    if (!WorkFiles.exists(file)) return NamesStore.EMPTY
    return try {
        CheckpointNames.decode(JSONObject(WorkFiles.read(file)))
    } catch (error: IOException) {
        Log.w(NAMES_TAG, "Cannot read the draft names of $noteId", error)
        NamesStore.EMPTY
    } catch (error: JSONException) {
        Log.w(NAMES_TAG, "Cannot parse the draft names of $noteId", error)
        NamesStore.EMPTY
    } catch (error: IllegalArgumentException) {
        Log.w(NAMES_TAG, "Cannot parse the draft names of $noteId", error)
        NamesStore.EMPTY
    }
}

private const val NAMES_TAG = "NamesStore"

/**
 * The draft names of one note (architecture 3.6): a handle on [NamesStore] for the job's `JobStorage.names` port and
 * the Note screen. P5 adds `close()`, which ends naming at the attribution step.
 */
class DraftNames internal constructor(val noteId: String, private val store: NamesStore) {
    @WorkerThread
    fun currentBlocking(): CheckpointNames = store.currentBlocking(noteId)

    suspend fun current(): CheckpointNames = store.current(noteId)

    fun observe(): Flow<CheckpointNames> = store.observe(noteId)

    @WorkerThread
    fun mutateBlocking(reducer: (CheckpointNames) -> CheckpointNames): CheckpointNames =
        store.mutateBlocking(noteId, reducer)

    suspend fun mutate(reducer: (CheckpointNames) -> CheckpointNames): CheckpointNames = store.mutate(noteId, reducer)
}
