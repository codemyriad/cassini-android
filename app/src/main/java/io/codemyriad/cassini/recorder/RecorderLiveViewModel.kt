package io.codemyriad.cassini.recorder

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.codemyriad.cassini.core.format.Word
import io.codemyriad.cassini.note.NoteTranscripts
import io.codemyriad.cassini.ui.components.TurnUi
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.stateIn

/** What the live transcript screen needs from the app; [GraphRecorderLivePorts] in the app, fakes in tests. */
interface RecorderLivePorts {
    /** The recording the recorder makes now ([RecorderSync.live]). */
    val live: Flow<RecorderLive?>

    /** The name of the bound recorder, for "From …". */
    val deviceName: Flow<String?>

    /** The dispatcher that builds the turns: never the main thread (a long recording has many words). */
    val compute: CoroutineDispatcher get() = Dispatchers.Default

    /** "Speaker N" in the app language. */
    fun placeholderLabel(number: Int): String
}

/** Where the live recording is, as the screen's status says it. */
enum class RecorderLiveStatus {
    /** Nothing recorded since the screen opened: the recorder does not record, or the app has not reached it yet. */
    WAITING,

    /** The recorder records and the app follows it. */
    RECORDING,

    /** The recorder records, but the Bluetooth link dropped: the next sync continues. */
    RECONNECTING,

    /** The recorder stopped: the app copies the rest and saves the meeting. */
    SAVING,

    /** Saved: its meeting opens. */
    SAVED,

    /** The recording ended without a meeting (deleted on the recorder, or refused). */
    ENDED,
}

/**
 * The live transcript screen (D-1275): the [status], how long the recorder has recorded ([recordingMs]), the bound
 * recorder's name, and the provisional [turns] as the live precompute writes them, drawn as a running draft.
 */
@Immutable
data class RecorderLiveUiState(
    val status: RecorderLiveStatus = RecorderLiveStatus.WAITING,
    val deviceName: String? = null,
    val recordingMs: Long = 0L,
    val turns: ImmutableList<TurnUi> = persistentListOf(),
)

sealed interface RecorderLiveEffect {
    /** The recording is the note [noteId] now: its meeting takes over from the live draft. */
    data class OpenNote(val noteId: String) : RecorderLiveEffect
}

/**
 * The live transcript of the recording the bound recorder makes now (D-1275). It follows [RecorderLiveBoard]: the
 * words become draft turns off the main thread, the turns stay on screen when the link drops or the recording ends,
 * and the saved note opens once ([RecorderLiveEffect.OpenNote]), so the meeting takes over without an empty frame.
 */
class RecorderLiveViewModel(private val ports: RecorderLivePorts) : ViewModel() {
    private val effectChannel = Channel<RecorderLiveEffect>(Channel.BUFFERED)
    private var opened: String? = null

    val effects: Flow<RecorderLiveEffect> = effectChannel.receiveAsFlow()

    val state: StateFlow<RecorderLiveUiState> = combine(
        ports.live
            .onEach(::openWhenSaved)
            .scan(Frame()) { frame, live -> next(frame, live) }
            .flowOn(ports.compute),
        ports.deviceName,
    ) { frame, device -> frame.ui.copy(deviceName = device) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), RecorderLiveUiState())

    private fun openWhenSaved(live: RecorderLive?) {
        val noteId = live?.noteId?.takeIf { live.phase == RecorderLive.Phase.SAVED } ?: return
        if (noteId != opened) {
            opened = noteId
            effectChannel.trySend(RecorderLiveEffect.OpenNote(noteId))
        }
    }

    /** The screen after [live]; the turns are built again only when the words or their settled range change. */
    private fun next(frame: Frame, live: RecorderLive?): Frame {
        if (live == null) {
            val status = if (frame.id == null) RecorderLiveStatus.WAITING else RecorderLiveStatus.ENDED
            return frame.copy(ui = frame.ui.copy(status = status))
        }
        // Another id is another recording, even under the same name (a reused number): its transcript starts empty.
        val sameRecording = live.id == frame.id
        val tentativeFromMs = if (live.phase == RecorderLive.Phase.RECORDING) live.doneMs - SETTLE_MS else null
        val turns = when {
            sameRecording && live.words === frame.words && live.labels == frame.labels &&
                tentativeFromMs == frame.tentativeFromMs -> frame.ui.turns
            // A precompute that has not caught up yet keeps the turns already shown.
            live.words.isEmpty() -> if (sameRecording) frame.ui.turns else persistentListOf()
            else -> NoteTranscripts.draft(
                live.words,
                labels = live.labels,
                automatic = live.labels.keys,
                suggestions = emptyMap(),
                tentativeFromMs = tentativeFromMs,
                placeholderLabel = ports::placeholderLabel,
            ).turns
        }
        return Frame(
            id = live.id,
            words = live.words,
            labels = live.labels,
            tentativeFromMs = tentativeFromMs,
            ui = RecorderLiveUiState(status = statusOf(live), recordingMs = live.recordingMs, turns = turns),
        )
    }

    private fun statusOf(live: RecorderLive): RecorderLiveStatus = when (live.phase) {
        RecorderLive.Phase.RECORDING -> if (live.linked) RecorderLiveStatus.RECORDING else RecorderLiveStatus.RECONNECTING
        RecorderLive.Phase.SAVING -> RecorderLiveStatus.SAVING
        RecorderLive.Phase.SAVED -> RecorderLiveStatus.SAVED
    }

    private data class Frame(
        val id: Long? = null,
        val words: List<Word> = emptyList(),
        val labels: Map<String, String> = emptyMap(),
        val tentativeFromMs: Long? = null,
        val ui: RecorderLiveUiState = RecorderLiveUiState(),
    )

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L

        /** As the job's draft: the last 2 s of words can still change, so they are drawn as unsettled. */
        const val SETTLE_MS = 2_000L
    }
}
