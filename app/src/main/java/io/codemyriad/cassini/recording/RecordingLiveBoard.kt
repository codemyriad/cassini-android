package io.codemyriad.cassini.recording

import io.codemyriad.cassini.core.format.Word
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Live provisional words produced by [io.codemyriad.cassini.engine.job.RecordingPrecomputer] during an active
 * standard phone recording (D-1337).
 */
data class RecordingLiveTranscript(
    val noteId: String,
    val doneMs: Long = 0L,
    val words: List<Word> = emptyList(),
    val labels: Map<String, String> = emptyMap(),
)

/**
 * Thread-safe holder of live provisional words for the active standard phone recording (D-1337).
 *
 * Every write is an atomic [MutableStateFlow.update] and can arrive from the background inference thread.
 * Words are monotonic per [noteId]: a precompute worker that restarts from its checkpoint after a pause,
 * backgrounding, or thermal backoff reports an earlier [doneMs] first; the board keeps the words already shown
 * until the new worker passes them so the transcript never shrinks or flashes empty on screen.
 */
class RecordingLiveBoard {
    private val current = MutableStateFlow<RecordingLiveTranscript?>(null)

    val state: StateFlow<RecordingLiveTranscript?> = current.asStateFlow()

    /** Publishes [words] transcribed up to [doneMs] for [noteId]. */
    fun publish(noteId: String, doneMs: Long, words: List<Word>, labels: Map<String, String> = emptyMap()) {
        if (words.isEmpty()) return
        current.update { existing ->
            when {
                existing == null || existing.noteId != noteId ->
                    RecordingLiveTranscript(noteId = noteId, doneMs = doneMs, words = words, labels = labels)
                doneMs >= existing.doneMs ->
                    existing.copy(doneMs = doneMs, words = words, labels = labels)
                else -> existing
            }
        }
    }

    /** Clears live words for [noteId] (or all when [noteId] is null) once the recording ends. */
    fun clear(noteId: String? = null) {
        current.update { existing ->
            if (noteId == null || existing?.noteId == noteId) null else existing
        }
    }
}
