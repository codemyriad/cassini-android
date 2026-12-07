package io.codemyriad.cassini.recorder

import io.codemyriad.cassini.core.format.Word
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * A recording that the bound recorder makes now, as the live transcript screen shows it (D-1275): its file [name], how
 * long it has recorded by its last STAT ([recordingMs]), the provisional [words] of the live precompute up to [doneMs],
 * and, once imported, its [noteId]. [linked] is false while the Bluetooth link is down: the recorder still records, and
 * the next sync continues the same recording.
 */
data class RecorderLive(
    val name: String,
    val phase: Phase,
    val recordingMs: Long = 0L,
    val words: List<Word> = emptyList(),
    val doneMs: Long = 0L,
    val linked: Boolean = true,
    val noteId: String? = null,
) {
    enum class Phase {
        /** The recorder records [name], and the app streams it. */
        RECORDING,

        /** The recorder stopped: the app copies the rest, imports it and hands the transcript to the note. */
        SAVING,

        /** Imported as [noteId]: the note continues the transcript. */
        SAVED,
    }
}

/**
 * The live recording of the recorder sync, written by [RecorderLiveTailer] (recording, saving, saved) and by the live
 * precompute (words), read by the live transcript screen. Every write is an atomic [MutableStateFlow.update] and can
 * come from any thread: the tailer runs on the sync's dispatcher, the words come from the inference thread.
 */
class RecorderLiveBoard {
    private val current = MutableStateFlow<RecorderLive?>(null)

    val state: StateFlow<RecorderLive?> = current.asStateFlow()

    /** The recorder records [name] for [recordingMs] now. A new name starts a new live recording. */
    fun recording(name: String, recordingMs: Long) = current.update { live ->
        if (live != null && live.name.equals(name, ignoreCase = true) && live.phase == RecorderLive.Phase.RECORDING) {
            live.copy(recordingMs = maxOf(live.recordingMs, recordingMs), linked = true)
        } else {
            RecorderLive(name, RecorderLive.Phase.RECORDING, recordingMs = recordingMs.coerceAtLeast(0L))
        }
    }

    /**
     * The live precompute of [name] transcribed up to [doneMs]. A worker that restarts from its checkpoint reports an
     * earlier [doneMs] with fewer words first; the screen keeps the words it has until the new worker passes them, so
     * the transcript never shrinks on screen.
     */
    fun words(name: String, doneMs: Long, words: List<Word>) = current.update { live ->
        val newer = live != null && live.isLive(name) && doneMs >= live.doneMs
        if (newer) live?.copy(words = words, doneMs = doneMs) else live
    }

    /** The link to the recorder dropped while it records [name]; the words stay. */
    fun interrupted(name: String) = current.update { live ->
        if (live.isLive(name)) live?.copy(linked = false) else live
    }

    /** The recorder stopped recording [name]: the app copies the rest and imports it. */
    fun saving(name: String) = current.update { live ->
        if (live.isLive(name)) live?.copy(phase = RecorderLive.Phase.SAVING, linked = true) else live
    }

    /**
     * [name] is the note [noteId] now: the live tail imported it, or a later sync copied the rest after the recorder
     * stopped while the link was down. An import of any other recording leaves the live one alone.
     */
    fun saved(name: String, noteId: String) = current.update { live ->
        if (live.isLive(name)) live?.copy(phase = RecorderLive.Phase.SAVED, noteId = noteId, linked = true) else live
    }

    /** [name] ended without a note (deleted on the recorder, or refused by the import): nothing is live any more. */
    fun ended(name: String) = current.update { live -> if (live.isLive(name)) null else live }

    /** A sync found the recorder not recording: a recording still shown as recording ended while the link was down. */
    fun notRecording() = current.update { live -> if (live?.phase == RecorderLive.Phase.RECORDING) null else live }

    private fun RecorderLive?.isLive(name: String): Boolean =
        this != null && this.name.equals(name, ignoreCase = true) && phase != RecorderLive.Phase.SAVED
}
