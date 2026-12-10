package io.codemyriad.cassini.recorder

import io.codemyriad.cassini.core.format.Word
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import java.util.concurrent.atomic.AtomicLong

/**
 * A recording that a bound recorder makes now, as the live transcript screen shows it (D-1275): the recorder's
 * [address] and its file [name], how long it has recorded by its last STAT ([recordingMs]), the provisional [words] of
 * the live precompute up to [doneMs], and, once imported, its [noteId]. [linked] is false while the Bluetooth link is
 * down: the next sync continues the same recording.
 *
 * [id] tells recordings apart that share an address and a name: the recorder reuses `REC_NNNN.wav` names, and a
 * recording that replaced the one the app had started gets a new id, so the words and the time of the old one never
 * show for it.
 */
data class RecorderLive(
    val id: Long,
    val address: String,
    val name: String,
    val phase: Phase,
    val recordingMs: Long = 0L,
    val words: List<Word> = emptyList(),
    val labels: Map<String, String> = emptyMap(),
    val doneMs: Long = 0L,
    val linked: Boolean = true,
    val noteId: String? = null,
) {
    enum class Phase {
        /** The recorder records [name], and the app streams it. */
        RECORDING,

        /** The recorder stopped: the app copies the rest and imports it, now or in a later sync. */
        SAVING,

        /** Imported as [noteId]: the note continues the transcript. */
        SAVED,
    }

    internal fun isFile(address: String, name: String): Boolean =
        this.address.equals(address, ignoreCase = true) && this.name.equals(name, ignoreCase = true)
}

/**
 * The live recording of the recorder sync, written by [RecorderLiveTailer] (recording, saving, saved), by the live
 * precompute (words) and by [RecorderSync] (an import after an offline stop, a replaced file), read by the live
 * transcript screen. Every write is an atomic [MutableStateFlow.update] and can come from any thread: the tailer runs on
 * the sync's dispatcher, the words come from the inference thread.
 *
 * The tailer writes by [RecorderLive.id], from [begin]: a late write of a recording that was replaced changes nothing.
 * The sync, which knows only the file, writes by address and name.
 */
@Suppress("TooManyFunctions") // One write per event of the tailer, the precompute and the sync.
class RecorderLiveBoard {
    private val current = MutableStateFlow<RecorderLive?>(null)
    private val ids = AtomicLong()

    val state: StateFlow<RecorderLive?> = current.asStateFlow()

    /**
     * The tailer streams [name] of [address], recorded for [recordingMs]; returns the id of the live recording. It
     * continues the recording on the board only when that one is still recording and [fresh] is false: [fresh] is
     * true when the app starts the file from its first byte (a new recording, or one that replaced the file it had).
     */
    fun begin(address: String, name: String, recordingMs: Long, fresh: Boolean): Long {
        val newId = ids.incrementAndGet()
        val live = current.updateAndGet { live ->
            val continues = live?.takeIf { it.phase == RecorderLive.Phase.RECORDING }?.isFile(address, name) == true
            if (!fresh && continues) {
                live.copy(recordingMs = maxOf(live.recordingMs, recordingMs), linked = true)
            } else {
                RecorderLive(newId, address, name, RecorderLive.Phase.RECORDING, recordingMs.coerceAtLeast(0L))
            }
        }
        return checkNotNull(live).id
    }

    /** The recorder still records [id], for [recordingMs] now. */
    fun recording(id: Long, recordingMs: Long) = update(id) { live ->
        if (live.phase == RecorderLive.Phase.RECORDING) {
            live.copy(recordingMs = maxOf(live.recordingMs, recordingMs), linked = true)
        } else {
            live
        }
    }

    /**
     * The live precompute of [id] transcribed up to [doneMs]. A worker that restarts from its checkpoint reports an
     * earlier [doneMs] with fewer words first; the screen keeps the words it has until the new worker passes them, so
     * the transcript never shrinks on screen.
     */
    fun words(
        id: Long,
        doneMs: Long,
        words: List<Word>,
        labels: Map<String, String> = emptyMap(),
    ) = update(id) { live ->
        if (doneMs >= live.doneMs) live.copy(words = words, doneMs = doneMs, labels = labels) else live
    }

    /** The link dropped, or the import of [id] failed for now: the next sync continues it, and the words stay. */
    fun interrupted(id: Long) = update(id) { it.copy(linked = false) }

    /** The recorder stopped recording [id]: the app copies the rest and imports it. */
    fun saving(id: Long) = update(id) { it.copy(phase = RecorderLive.Phase.SAVING, linked = true) }

    /** [id] is the note [noteId] now. */
    fun saved(id: Long, noteId: String) = update(id) {
        it.copy(phase = RecorderLive.Phase.SAVED, noteId = noteId, linked = true)
    }

    /** [id] ended without a note (deleted on the recorder, or refused by the import): nothing is live any more. */
    fun ended(id: Long) = update(id) { null }

    /** A sync copies the rest of [name] of [address] after the recorder stopped while the link was down. */
    fun saving(address: String, name: String) = update(address, name) {
        it.copy(phase = RecorderLive.Phase.SAVING, linked = true)
    }

    /** A sync imported [name] of [address] as [noteId]. An import of any other file leaves the live one alone. */
    fun saved(address: String, name: String, noteId: String) = update(address, name) {
        it.copy(phase = RecorderLive.Phase.SAVED, noteId = noteId, linked = true)
    }

    /** The import refused [name] of [address] for good: it has no note to open. */
    fun ended(address: String, name: String) = update(address, name) { null }

    /**
     * The recorder replaced [name] of [address] while the link was down (a reused number): the sync copies it from its
     * first byte. It is another recording: its words and time start again, under a new id.
     */
    fun replaced(address: String, name: String) {
        val newId = ids.incrementAndGet()
        update(address, name) { RecorderLive(newId, address, name, RecorderLive.Phase.SAVING, linked = false) }
    }

    /**
     * A sync of [address] found the recorder not recording, while the board still shows [name] recording: it stopped
     * while the link was down. While the recording waits on the recorder for a later sync ([pending]: a temporary
     * import failure, or a download not done yet), it shows as saving, so the import that follows still hands it to
     * its note; else it ended.
     */
    fun stoppedOffline(address: String, name: String, pending: Boolean) = update(address, name) { live ->
        when {
            live.phase != RecorderLive.Phase.RECORDING -> live
            pending -> live.copy(phase = RecorderLive.Phase.SAVING, linked = false)
            else -> null
        }
    }

    /** Changes the live recording [id] while it is not saved yet. */
    private fun update(id: Long, change: (RecorderLive) -> RecorderLive?) = current.update { live ->
        if (live != null && live.id == id && live.phase != RecorderLive.Phase.SAVED) change(live) else live
    }

    /** Changes the live recording of [name] on [address] while it is not saved yet. */
    private fun update(address: String, name: String, change: (RecorderLive) -> RecorderLive?) =
        current.update { live ->
            if (live != null && live.isFile(address, name) && live.phase != RecorderLive.Phase.SAVED) {
                change(live)
            } else {
                live
            }
        }
}
