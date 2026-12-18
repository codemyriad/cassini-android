package io.codemyriad.zirmeto.ui.settings

import androidx.compose.runtime.Immutable
import io.codemyriad.zirmeto.ui.banner.BannerSpec
import io.codemyriad.zirmeto.ui.format.ModelPartUi
import kotlinx.collections.immutable.ImmutableList

/**
 * D103 Settings map and deeper choices. Counts and duration come from the live Library; [version] is the installed
 * version name. Speaker processing choices are independent of download permission and apply to new job runs.
 * [rememberVoices] is "Remember people I name" (D103), the default of "Remember this voice".
 */
@Immutable
data class SettingsUiState(
    val language: LanguageChoice,
    val models: ImmutableList<ModelRowUi>,
    val voices: Int,
    val trash: Int,
    val version: String,
    val meetings: Int = 0,
    val audioDurationMs: Long = 0,
    val tellSpeakersApart: Boolean = true,
    val recogniseVoices: Boolean = true,
    val rememberVoices: Boolean = true,
    val autoNameVoices: Boolean = false,
    val verbatim: Boolean = false,
    val transcribeRightAway: Boolean = true,
    val speakerSaving: Boolean = false,
    val speakerError: Boolean = false,
    val copyrightYear: String = "2026",
    val notificationsOff: Boolean = false,
    val speechModel: SpeechModelUi = SpeechModelUi.PARAKEET,
    val includedAvailable: Boolean = false,
    val speechChecking: Boolean = false,
    val parakeetSuggestion: BannerSpec? = null,
    val parakeetNowDefault: Boolean = false,
    val backup: BackupSettingsUi? = null,
    /** Eight taps on the version in About unlocked Experimental features (D-1178); until then the map hides them. */
    val experimentalUnlocked: Boolean = false,
    /** "Voice recorder" in Experimental features: the recorder integration and its Recorder row. */
    val voiceRecorderEnabled: Boolean = false,
    /** D117: the downloaded model whose confirmation 6 ("Remove {model}?") is open; null when none is. */
    val removeConfirm: ModelRowUi? = null,
    /**
     * D117: the speech model in use was removed and new meetings fall back to Whistle; shows
     * `models.parakeetUltra.removedFallback`. Never set where Whistle is unavailable (D75.2).
     */
    val speechRemovedFallback: Boolean = false,
    val cohereRemovedFallback: Boolean = false,
    /** D117: a transcription or precomputation is reading the model files, so no model row offers "Remove…". */
    val modelsInUse: Boolean = false,
    /** The optional Cohere Transcribe 2 Nano row (D-1341): its install status, null when the phone cannot run it. */
    val semanticModel: SemanticModelUi? = null,
    val cohereNano: ModelStatusUi? = null,
    /** Bytes the Cohere Transcribe 2 Nano download fetches, shown on its row. */
    val cohereNanoBytes: Long = 0,
)

/**
 * The app language (coordination D50, D50.1, D53): [PHONE] follows the system, then the six app languages with their
 * BCP 47 [tag]. [OTHER] is a language that is not one of them, set for the app outside Settings (adb, another app):
 * no choice of the sheet is selected, and each one, Phone included, sets the app language again.
 */
enum class LanguageChoice(val tag: String?) {
    PHONE(null),
    ENGLISH("en"),
    ITALIAN("it"),
    FRENCH("fr"),
    SPANISH("es"),
    PORTUGUESE_BRAZIL("pt-BR"),
    PORTUGUESE_PORTUGAL("pt-PT"),
    OTHER(null),
    ;

    companion object {
        /** The choices of the App language sheet, in its order. */
        val offered: List<LanguageChoice> = entries.filter { it != OTHER }
    }
}

/** One On-device models row: the part, its size in bytes and its status text. */
@Immutable
data class ModelRowUi(val part: ModelPartUi, val bytes: Long, val status: ModelStatusUi)

/** The status of a model row (features.md section 11). */
sealed interface ModelStatusUi {
    /** "Ready" (teal). */
    data object Ready : ModelStatusUi

    /** "Downloading 46%" (blue). */
    @Immutable
    data class Downloading(val percent: Int) : ModelStatusUi

    /** "Checking files" (blue). */
    data object Checking : ModelStatusUi

    /** "Downloads with next transcription" (consented and missing; amber). */
    data object Pending : ModelStatusUi

    /** "Not downloaded" (no consent); the row opens Model download. */
    data object NotDownloaded : ModelStatusUi

    /** "Download failed — tap to try again" (red). */
    data object Failed : ModelStatusUi
}

/** Engine labels for Settings; engine and storage types stay outside :ui. */
enum class SpeechModelUi { INCLUDED, PARAKEET, COHERE_NANO }

/** A missing or failed part can start from Settings, including after Cancel or restart. */
val ModelStatusUi.canOpenDownload: Boolean
    get() = when (this) {
        ModelStatusUi.NotDownloaded, ModelStatusUi.Failed, ModelStatusUi.Pending -> true
        else -> false
    }

/** D117: only a downloaded, verified part has "Remove…"; one being installed or missing has nothing to remove. */
val ModelStatusUi.canRemove: Boolean
    get() = this == ModelStatusUi.Ready

val ModelStatusUi.isInstalling: Boolean
    get() = this is ModelStatusUi.Downloading || this == ModelStatusUi.Checking

/**
 * The device-local choices of Moving and backup (PARITY Wave 6 contract §3, D98). No switch claims that Android has
 * completed a backup. [transferAvailable] and [cloudAvailable] are false before API 28, where Android cannot tell the
 * transports apart; [cloud] and [transfer] are the stored choices; [voices] is "Include saved voices in backups".
 * [quotaExceeded] / [cloudQuotaExceeded] are the size refusals of the last transfer / cloud attempt.
 */
@Immutable
data class BackupSettingsUi(
    val transfer: Boolean,
    val transferAvailable: Boolean,
    val quotaExceeded: Boolean,
    val saving: Boolean = false,
    val error: Boolean = false,
    val cloud: Boolean = true,
    val cloudAvailable: Boolean = transferAvailable,
    val voices: Boolean = true,
    val cloudQuotaExceeded: Boolean = false,
) {
    val cloudOn: Boolean get() = cloudAvailable && cloud
    val transferOn: Boolean get() = transferAvailable && transfer

    /** No automatic copy leaves the phone: only now may the copy say "this phone only". */
    val phoneOnly: Boolean get() = !cloudOn && !transferOn
}

/** Second-layer Settings destinations. */
enum class SettingsPage { MAP, TRANSCRIPTION, SPEAKERS, BACKUP, BACKUP_DETAILS, ABOUT, EXPERIMENTAL }

/**
 * A row that `:app` owns, with its text already localized: the Recorder row of Settings › Experimental features
 * (docs/recorder-sync.md, D-1178), shown while "Voice recorder" is on.
 */
@Immutable
data class SettingsExtraRow(val title: String, val answer: String)

/** One independently downloadable search bundle, including the localized result of the last operation. */
@Immutable
data class SemanticModelUi(
    val status: ModelStatusUi,
    val bytes: Long,
    @androidx.annotation.StringRes val error: Int? = null,
    val cancellable: Boolean = status is ModelStatusUi.Downloading,
)
