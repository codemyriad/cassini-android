package io.codemyriad.cassini.ui.recording

import androidx.compose.runtime.Immutable
import io.codemyriad.cassini.ui.banner.BannerAction as BannerButton

/** What the Recording screen asks for (features.md section 2). */
sealed interface RecordingEvent {
    @Immutable
    data class Title(val text: String) : RecordingEvent

    data object PauseResume : RecordingEvent

    data object Finish : RecordingEvent

    /** D116 (D-1290): "Mark a moment" at the current recording timestamp. */
    data object MarkMoment : RecordingEvent

    /**
     * The header chevron: go to the Library, the recording continues. System back is handled by the navigation in
     * :app (docs/ui-fidelity.md, contract change 3).
     */
    data object Minimise : RecordingEvent

    /** The Library control: the same as [Minimise]. */
    data object OpenLibrary : RecordingEvent

    /** The system settings of the app (microphone access off). */
    data object OpenSettings : RecordingEvent

    @Immutable
    data class BannerAction(val id: String, val action: BannerButton) : RecordingEvent
}
