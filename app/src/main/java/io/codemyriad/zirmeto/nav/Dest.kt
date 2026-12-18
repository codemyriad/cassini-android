package io.codemyriad.zirmeto.nav

import androidx.navigation3.runtime.NavKey
import io.codemyriad.zirmeto.core.models.ModelPart
import kotlinx.serialization.Serializable

// The destinations of the app (docs/architecture.md section 6). Navigation 3 saves the back stack with
// kotlinx-serialization, so every key is @Serializable; proguard-rules.pro keeps them in the minified build.
// Sheets and dialogs are ViewModel state, not destinations; "Transcribing" is a mode of the Note screen.

/** The root. Back from it leaves the app. */
@Serializable
data object LibraryKey : NavKey

/**
 * One note. [query] is the Library search that opened it; the in-note search starts with it. [start] is a row of the
 * Library's Note actions sheet that the Note screen carries out once when it opens (an export or Document info).
 */
@Serializable
data class NoteKey(val noteId: String, val query: String? = null, val start: NoteStart? = null) : NavKey

/** A Library actions sheet row that the Note screen does for it: the exports and Document info. */
@Serializable
enum class NoteStart {
    SAVE_DOCUMENT,
    SAVE_TEXT,
    SAVE_MARKDOWN,
    SAVE_SRT,
    SAVE_VTT,
    SHARE_DOCUMENT,
    SHARE_TEXT,
    SHARE_MARKDOWN,
    SHARE_SRT,
    SHARE_VTT,
    DOCUMENT_INFO,
}

/** The active recording. Back minimises it; the recording continues. */
@Serializable
data class RecordingKey(val returnOnly: Boolean) : NavKey

/** The model download consent. With [noteId] it transcribes that note once the models are there. */
@Serializable
data class ModelDownloadKey(
    val noteId: String? = null,
    val parakeetOnly: Boolean = false,
    /** A Settings row requests only this part, independent of the selected speech recognizer. */
    val part: ModelPart? = null,
) : NavKey

@Serializable
data object SettingsKey : NavKey

@Serializable
data object SavedVoicesKey : NavKey

/** The Recorder screen (docs/recorder-sync.md), reached from Settings. */
@Serializable
data object RecorderKey : NavKey

/** The live transcript of the recording the recorder makes now (D-1275), reached from the Recorder screen. */
@Serializable
data object RecorderLiveKey : NavKey

@Serializable
data object TrashKey : NavKey

@Serializable
data object LicensesKey : NavKey

/** A third-layer text reached directly from Settings. */
@Serializable
data class LicenseDetailKey(val entry: String) : NavKey

@Serializable
data class ModelGuideKey(val pending: Boolean = false) : NavKey

@Serializable
data class OptionalDownloadKey(val model: io.codemyriad.zirmeto.ui.models.OptionalModel) : NavKey
