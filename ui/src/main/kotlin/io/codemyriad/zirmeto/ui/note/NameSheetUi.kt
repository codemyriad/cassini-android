package io.codemyriad.zirmeto.ui.note

import androidx.compose.runtime.Immutable
import io.codemyriad.zirmeto.ui.components.SpeakerNameUi
import io.codemyriad.zirmeto.ui.theme.SpeakerTone
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

/**
 * The Name a speaker sheet (board 04, features.md section 4; ui.md section 7), as the `SpeakerNaming` reducer
 * produces it.
 *
 * - Header: [label] in ink, speaking time [speakingMs], Play sample enabled by [canSample];
 *   [sampling] while the sample plays.
 * - [name] is the field's text. [nameFieldFocused] gives the field the focused look without a caret (fixtures,
 *   board 04); the screen otherwise follows real focus.
 * - [voices] are the rows shown (at most 3 until "Show all" is pressed); [showAll] shows the "Show all" row because
 *   more exist. [ranked] picks the header: "Saved voices, closest first" with a voiceprint, else "Saved voices"
 *   (sorted by name). An empty list hides the card.
 * - [samePerson] is the saved name of the "Is this the same person?" question, [renameSaved] the saved name of the
 *   "Also rename the saved voice?" question, [notName] the voice name of the "Not <name>?" button; null hides each.
 * - [quote] is the selected speaker’s bounded speech excerpt.
 * - [remember] is the native switch; [rememberEnabled] false disables it with [rememberReason].
 * - [canMerge] shows "Merge into…"; [save] is the Save state (it applies the changes of every speaker); [draft] is
 *   true while the job runs.
 * - [speakers] is the speaker row across the top (D112 / L-86), in the order of the names under the meeting title;
 *   empty hides it. The row's selected chip is [speakerId].
 * - [background] is the Background voice switch; [canBackground] false hides its card (a running job's draft
 *   names). While [background] is on the name field, the saved voices and "Merge into…" are disabled and Remember is
 *   hidden.
 *
 * [name] is the text of a field. The field keeps its own copy and sends each change as [NameSheetEvent.NameChanged]; it
 * takes a different text from the state only when that text is not one it sent (SyncedText). Thus the
 * ViewModel can update this value through its StateFlow.
 */
@Immutable
data class NameSheetUi(
    val speakerId: String,
    val label: SpeakerNameUi,
    val tone: SpeakerTone,
    val speakingMs: Long,
    val canSample: Boolean,
    val sampling: Boolean = false,
    val name: String,
    val voices: ImmutableList<VoiceOptionUi>,
    val showAll: Boolean = false,
    val ranked: Boolean,
    val samePerson: String? = null,
    val renameSaved: String? = null,
    val notName: String? = null,
    val remember: Boolean,
    val rememberEnabled: Boolean,
    val rememberReason: RememberReason? = null,
    val canMerge: Boolean,
    val save: SaveState,
    val nameFieldFocused: Boolean = false,
    val draft: Boolean = false,
    val quote: String = "",
    val speakers: ImmutableList<SpeakerChipUi> = persistentListOf(),
    val background: Boolean = false,
    val canBackground: Boolean = false,
)

/**
 * One chip of the speaker row: [label] with its colour dot ([tone]); a [background] voice has a hollow dot and a grey
 * name.
 */
@Immutable
data class SpeakerChipUi(
    val speakerId: String,
    val label: SpeakerNameUi,
    val tone: SpeakerTone,
    val background: Boolean = false,
)

/** A saved voice in the Name sheet list; [likely] adds a neutral tag; [tone] comes from its stored colour slot. */
@Immutable
data class VoiceOptionUi(
    val id: String,
    val name: String,
    val likely: Boolean = false,
    val tone: SpeakerTone = SpeakerTone.One,
)

/** Why Remember is disabled (features.md section 4, item 7). */
enum class RememberReason {
    /** This transcription did not collect voice clips. Saving the name is still possible. */
    NOT_THIS_RUN,

    /** The transcript contains enough speech but no saved voiceprint for this speaker. */
    NO_PRINT,

    /** "Too little speech to remember this voice." (under 4 s). */
    TOO_LITTLE_SPEECH,

    /** "Recognising saved voices isn't installed yet." */
    NO_MODEL,
}

/** The Save button (features.md section 4, item 8; ui.md section 11, item 12); "Save name" before D112. */
enum class SaveState {
    ENABLED,

    /** Nothing to save: 38 % alpha, no click. */
    DISABLED,

    /** A question is open: Save looks enabled, but a press sends [NameSheetEvent.SaveBlocked] instead of saving. */
    BLOCKED_BY_QUESTION,
}

/** What the Name sheet asks for. */
sealed interface NameSheetEvent {
    @Immutable
    data class NameChanged(val text: String) : NameSheetEvent

    data object PlaySample : NameSheetEvent

    data object StopSample : NameSheetEvent

    /** A voice row: fill the field with its name and bind the voice. */
    @Immutable
    data class PickVoice(val voiceId: String) : NameSheetEvent

    data object ShowAll : NameSheetEvent

    data object SamePerson : NameSheetEvent

    data object SomeoneElse : NameSheetEvent

    data object RenameSaved : NameSheetEvent

    data object NotName : NameSheetEvent

    @Immutable
    data class RememberChanged(val remember: Boolean) : NameSheetEvent

    data object MergeInto : NameSheetEvent

    /** A chip of the speaker row: show that speaker's form, keeping every change made so far. */
    @Immutable
    data class SelectSpeaker(val speakerId: String) : NameSheetEvent

    /** The Background voice card (the whole card toggles). */
    @Immutable
    data class BackgroundChanged(val background: Boolean) : NameSheetEvent

    data object Cancel : NameSheetEvent

    data object Save : NameSheetEvent

    /** The Settings link of "Voice recognition is off. Turn it on in Settings to remember voices." (QA 25 Nov). */
    data object OpenSettings : NameSheetEvent

    /**
     * Save was pressed while [SaveState.BLOCKED_BY_QUESTION]: the screen moves accessibility focus to the question
     * and announces "Answer the question above first"; the ViewModel may pulse the card.
     */
    data object SaveBlocked : NameSheetEvent
}
