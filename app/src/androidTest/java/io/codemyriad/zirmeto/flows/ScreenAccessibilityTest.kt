package io.codemyriad.zirmeto.flows

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.tryPerformAccessibilityChecks
import io.codemyriad.zirmeto.test.CiSmoke
import io.codemyriad.zirmeto.ui.components.NoteRowUi
import io.codemyriad.zirmeto.ui.components.NoteStatusUi
import io.codemyriad.zirmeto.ui.components.ProcessingCardUi
import io.codemyriad.zirmeto.ui.components.SpeakerNameUi
import io.codemyriad.zirmeto.ui.components.SuggestionUi
import io.codemyriad.zirmeto.ui.components.TurnUi
import io.codemyriad.zirmeto.ui.components.WaveformLevels
import io.codemyriad.zirmeto.ui.components.WordRef
import io.codemyriad.zirmeto.ui.components.WordUi
import io.codemyriad.zirmeto.ui.format.BatteryUi
import io.codemyriad.zirmeto.ui.format.DayLabel
import io.codemyriad.zirmeto.ui.format.ModelPartUi
import io.codemyriad.zirmeto.ui.format.ProgressHeadline
import io.codemyriad.zirmeto.ui.format.StageUi
import io.codemyriad.zirmeto.ui.format.TimeLeftUi
import io.codemyriad.zirmeto.ui.library.DaySection
import io.codemyriad.zirmeto.ui.library.LibraryScreen
import io.codemyriad.zirmeto.ui.library.LibraryUiState
import io.codemyriad.zirmeto.ui.library.ProgressBannerUi
import io.codemyriad.zirmeto.ui.library.ProgressLine
import io.codemyriad.zirmeto.ui.note.NoteChipsUi
import io.codemyriad.zirmeto.ui.note.NoteMode
import io.codemyriad.zirmeto.ui.note.NoteScreen
import io.codemyriad.zirmeto.ui.note.NoteSubtitleUi
import io.codemyriad.zirmeto.ui.note.NoteUiState
import io.codemyriad.zirmeto.ui.note.PlaybackUi
import io.codemyriad.zirmeto.ui.note.TrustUi
import io.codemyriad.zirmeto.ui.recording.CaptureFormat
import io.codemyriad.zirmeto.ui.recording.RecordingHint
import io.codemyriad.zirmeto.ui.recording.RecordingPhase
import io.codemyriad.zirmeto.ui.recording.RecordingScreen
import io.codemyriad.zirmeto.ui.recording.RecordingUiState
import io.codemyriad.zirmeto.ui.settings.LanguageChoice
import io.codemyriad.zirmeto.ui.settings.ModelRowUi
import io.codemyriad.zirmeto.ui.settings.ModelStatusUi
import io.codemyriad.zirmeto.ui.settings.SettingsScreen
import io.codemyriad.zirmeto.ui.settings.SettingsUiState
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme
import io.codemyriad.zirmeto.ui.theme.SpeakerTone
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import org.junit.Rule
import org.junit.Test
import java.time.LocalTime
import io.codemyriad.zirmeto.ui.R as UiR

/**
 * The Accessibility Test Framework checks of features.md section 14 on the Library, the Note screen (reading and
 * processing), Recording and Settings, each in states close to its board. They run on a device because the checks
 * skip Compose content under Robolectric (P2). [accessibilityValidator] fails on every ERROR or WARNING except the
 * small touch targets of the Library row suffixes.
 */
@CiSmoke
class ScreenAccessibilityTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun check(inline: Set<String>, idleBars: Set<String> = emptySet(), content: @Composable () -> Unit) {
        rule.enableAccessibilityChecks(accessibilityValidator(inline, idleBars))
        rule.setContent { ZirmetoTheme(darkTheme = false, content = content) }
        rule.onRoot().tryPerformAccessibilityChecks()
    }

    private fun text(id: Int): String = rule.activity.getString(id)

    @Test fun library() {
        val suffixes = setOf(text(UiR.string.ui_action_resume), text(UiR.string.ui_action_try_again))
        check(suffixes) { LibraryScreen(library, onEvent = {}) }
    }

    @Test fun noteReading() = check(emptySet()) { NoteScreen(reading, onEvent = {}) }

    @Test fun noteProcessing() = check(emptySet()) { NoteScreen(processing, onEvent = {}) }

    @Test fun recording() {
        val waveform = setOf(text(UiR.string.ui_recording_waveform))
        check(emptySet(), waveform) { RecordingScreen(recording, onEvent = {}) }
    }

    @Test fun settings() = check(emptySet()) { SettingsScreen(settings, onEvent = {}) }

    private companion object {
        const val SECOND = 1_000L
        const val MINUTE = 60 * SECOND
        const val MIB = 1_048_576L

        fun words(text: String, startMs: Long): ImmutableList<WordUi> =
            text.split(' ').mapIndexed { index, word -> WordUi(word, startMs + index * 400) }.toImmutableList()

        fun row(id: String, title: String, status: NoteStatusUi) =
            NoteRowUi(id = id, title = title, durationMs = 48 * MINUTE, time = LocalTime.of(10, 2), status = status)

        val library = LibraryUiState(
            progress = ProgressBannerUi(
                noteId = "weekly",
                title = "Weekly product sync",
                percent = 62,
                progress = 0.62f,
                line = ProgressLine.TimeLeft(TimeLeftUi.Range(6 * MINUTE, 9 * MINUTE)),
                queued = 1,
            ),
            // Every row fits above the bottom bar: a row under the bar's fade would give a false contrast finding.
            sections = persistentListOf(
                DaySection(
                    DayLabel.Today,
                    persistentListOf(
                        row("weekly", "Weekly product sync", NoteStatusUi.Transcribing).copy(highlighted = true),
                    ),
                ),
                DaySection(
                    DayLabel.Yesterday,
                    persistentListOf(
                        row("review", "Board review prep", NoteStatusUi.Paused(atMs = 12 * MINUTE)),
                        row("failed", "Team call", NoteStatusUi.Failed),
                    ),
                ),
            ),
        )

        val giulia = TurnUi(
            id = "t1",
            speakerId = "s1",
            name = SpeakerNameUi.Named("Giulia"),
            tone = SpeakerTone.One,
            startMs = 11 * MINUTE,
            words = words("Ok, then let's confirm the quantities first.", 11 * MINUTE),
        )
        val paolo = TurnUi(
            id = "t2",
            speakerId = "s2",
            name = SpeakerNameUi.Named("Paolo Ferri"),
            tone = SpeakerTone.Two,
            startMs = 11 * MINUTE + 41 * SECOND,
            auto = true,
            words = words("Yes, four hundred. The problem is the second delivery.", 11 * MINUTE + 41 * SECOND),
        )
        val speaker3 = TurnUi(
            id = "t3",
            speakerId = "s3",
            name = SpeakerNameUi.Placeholder(3),
            tone = SpeakerTone.Unnamed,
            startMs = 12 * MINUTE + 20 * SECOND,
            words = words("Can you send that in writing?", 12 * MINUTE + 20 * SECOND),
        )

        val reading = NoteUiState(
            noteId = "supplier",
            title = "Call with supplier",
            mode = NoteMode.Reading,
            chips = NoteChipsUi(trust = TrustUi.VERIFIED, speakers = 3),
            turns = persistentListOf(giulia, paolo, speaker3),
            activeWord = WordRef(paolo.id, 2),
            playback = PlaybackUi(positionMs = 11 * MINUTE + 44 * SECOND, durationMs = 23 * MINUTE, playing = true),
        )

        val processing = NoteUiState(
            noteId = "weekly",
            title = "Weekly product sync",
            subtitle = NoteSubtitleUi(DayLabel.Today, LocalTime.of(10, 2), 48 * MINUTE),
            mode = NoteMode.Processing(
                ProcessingCardUi(
                    headline = ProgressHeadline.FINDING_WORDS_AND_SPEAKERS,
                    rangeStartMs = 29 * MINUTE,
                    rangeEndMs = 29 * MINUTE + 45 * SECOND,
                    percent = 62,
                    stage = StageUi.WORDS_AND_VOICES,
                    skippedMatching = false,
                    timeLeft = TimeLeftUi.Range(6 * MINUTE, 9 * MINUTE),
                    doneMs = 29 * MINUTE + 52 * SECOND,
                    totalMs = 48 * MINUTE,
                    battery = BatteryUi.Projected(now = 54, atFinish = 41),
                    words = 4_812,
                    lowMemory = false,
                ),
            ),
            turns = persistentListOf(
                giulia,
                speaker3.copy(
                    name = SpeakerNameUi.Placeholder(2),
                    unsettledFrom = 0,
                    suggestion = SuggestionUi(voiceId = "luca", name = "Luca"),
                ),
            ),
        )

        val recording = RecordingUiState(
            phase = RecordingPhase.Recording,
            title = "Weekly product sync",
            elapsedMs = 24 * MINUTE + 7 * SECOND,
            levels = WaveformLevels(List(56) { index -> (index % 7) / 7f }.toImmutableList()),
            format = CaptureFormat.OPUS,
            sampleRateHz = 48_000,
            hint = RecordingHint.Space(31 * 60 * MINUTE),
        )

        val settings = SettingsUiState(
            language = LanguageChoice.PHONE,
            models = persistentListOf(
                ModelRowUi(ModelPartUi.SPEECH, 640 * MIB, ModelStatusUi.Ready),
                ModelRowUi(ModelPartUi.SPEAKERS, 62 * MIB, ModelStatusUi.Downloading(46)),
                ModelRowUi(ModelPartUi.VOICES, 28 * MIB, ModelStatusUi.NotDownloaded),
            ),
            voices = 4,
            trash = 2,
            version = "0.2.0",
            notificationsOff = true,
        )
    }
}
