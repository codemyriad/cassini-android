package io.codemyriad.zirmeto.ui.settings

import androidx.compose.runtime.Immutable
import io.codemyriad.zirmeto.ui.format.ModelPartUi

/** What Settings asks for (features.md section 11). */
sealed interface SettingsEvent {
    data class ChooseStyle(val verbatim: Boolean) : SettingsEvent
    data object DownloadSemantic : SettingsEvent
    data object CancelSemantic : SettingsEvent
    data object RemoveSemantic : SettingsEvent

    data object CancelCohereNano : SettingsEvent
    data object RemoveCohereNano : SettingsEvent

    data object DownloadParakeet : SettingsEvent

    data object DismissParakeet : SettingsEvent

    data object DismissParakeetDefault : SettingsEvent

    data class Transfer(val enabled: Boolean) : SettingsEvent

    /** "Encrypted cloud backup" (D98). */
    data class Cloud(val enabled: Boolean) : SettingsEvent

    /** "Include saved voices in backups" (D98). */
    data class IncludeVoices(val enabled: Boolean) : SettingsEvent

    data object Back : SettingsEvent

    @Immutable
    data class Language(val language: LanguageChoice) : SettingsEvent

    data class ChooseSpeech(val model: SpeechModelUi) : SettingsEvent

    /** A missing or failed optional model row opens Model download. */
    @Immutable
    data class OpenModel(val part: ModelPartUi) : SettingsEvent

    data class SpeakerChoice(val part: ModelPartUi, val enabled: Boolean) : SettingsEvent

    /**
     * D117 step 1: "Remove…" in a downloaded model row's options menu. It never deletes: it opens HARMONY §7
     * confirmation 6 ([SettingsUiState.removeConfirm]).
     */
    @Immutable
    data class RemoveModel(val part: ModelPartUi) : SettingsEvent

    /** D117 step 2: Remove in confirmation 6, the only control that deletes the model's files. */
    data object ConfirmRemoveModel : SettingsEvent

    /** Cancel, Esc, Back or a tap outside confirmation 6: every file stays in place. */
    data object DismissRemoveModel : SettingsEvent

    /** "Remember people I name" (D103): the default of "Remember this voice" in Name a speaker. */
    data class RememberVoices(val enabled: Boolean) : SettingsEvent

    /** "Name people automatically" (D106, L-58): off by default. */
    data class AutoNameVoices(val enabled: Boolean) : SettingsEvent

    /** "Transcribe right away" (D106, L-58): on by default. */
    data class TranscribeRightAway(val enabled: Boolean) : SettingsEvent

    data object OpenPrivacy : SettingsEvent

    data object OpenSources : SettingsEvent

    data object OpenHelp : SettingsEvent

    /** About › "Report a problem" (D110): opens the zirmeto.talk report page; nothing is attached. */
    data object OpenReportProblem : SettingsEvent

    data object OpenSourceCode : SettingsEvent

    data object OpenVoices : SettingsEvent

    data object OpenTrash : SettingsEvent

    /** "Source code and notices". */
    data object OpenLicenses : SettingsEvent

    /** The notifications banner's Turn on. */
    data object TurnOnNotifications : SettingsEvent

    /** The eighth tap on the version in About (D-1178). */
    data object UnlockExperimental : SettingsEvent

    /** The "Experimental features" switch: off turns them all off and hides the page from the map again. */
    data class ExperimentalFeatures(val enabled: Boolean) : SettingsEvent

    /** "Voice recorder" in Experimental features. */
    data class VoiceRecorder(val enabled: Boolean) : SettingsEvent
}
