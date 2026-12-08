package io.codemyriad.cassini.ui.note

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.codemyriad.cassini.ui.components.NoteRow
import io.codemyriad.cassini.ui.components.NoteRowUi
import io.codemyriad.cassini.ui.components.NoteStatusUi
import io.codemyriad.cassini.ui.format.DayLabel
import io.codemyriad.cassini.ui.format.ProvideFixedFormat
import io.codemyriad.cassini.ui.recording.CaptureFormat
import io.codemyriad.cassini.ui.recording.RecordingEvent
import io.codemyriad.cassini.ui.recording.RecordingPhase
import io.codemyriad.cassini.ui.recording.RecordingScreen
import io.codemyriad.cassini.ui.recording.RecordingUiState
import io.codemyriad.cassini.ui.theme.CassiniTheme
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalTime
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-rUS-w390dp-h844dp-xhdpi")
class MarkedMomentsUiTest {
    @get:Rule val rule = createComposeRule()

    @Test fun recordingMarkMomentPillIsEnabledWhileRecordingAndSendsEvent() {
        val events = mutableListOf<RecordingEvent>()
        rule.setContent {
            CassiniTheme {
                ProvideFixedFormat(Locale.US) {
                    RecordingScreen(
                        state = RecordingUiState(
                            phase = RecordingPhase.Recording,
                            title = "Design review",
                            elapsedMs = 12_000L,
                            format = CaptureFormat.OPUS,
                            sampleRateHz = 48_000,
                        ),
                        onEvent = events::add,
                    )
                }
            }
        }
        rule.onNodeWithTag("recording-mark-moment").assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals(listOf(RecordingEvent.MarkMoment), events)
    }

    @Test fun recordingMarkMomentPillIsDisabledWhileStarting() {
        rule.setContent {
            CassiniTheme {
                ProvideFixedFormat(Locale.US) {
                    RecordingScreen(
                        state = RecordingUiState(
                            phase = RecordingPhase.Starting,
                            title = "",
                            elapsedMs = 0L,
                            format = CaptureFormat.OPUS,
                            sampleRateHz = 48_000,
                        ),
                        onEvent = {},
                    )
                }
            }
        }
        rule.onNodeWithTag("recording-mark-moment").assertIsDisplayed().assertIsNotEnabled()
    }

    @Test fun noteScreenShowsCollapsibleMomentsCardAndPlayerBookmarkButton() {
        val events = mutableListOf<NoteEvent>()
        val moments = persistentListOf(
            MarkedMomentUi(
                id = "m1",
                atMs = 4_500L,
                speakerLabel = "Sam",
                previewText = "Welcome to the design review.",
            ),
            MarkedMomentUi(
                id = "m2",
                atMs = 14_000L,
                label = "Action item",
            ),
        )
        rule.setContent {
            CassiniTheme {
                ProvideFixedFormat(Locale.US) {
                    NoteScreen(
                        state = NoteUiState(
                            noteId = "n1",
                            title = "Design review",
                            mode = NoteMode.Reading,
                            moments = moments,
                            playback = PlaybackUi(
                                positionMs = 4_500L,
                                durationMs = 20_000L,
                                playing = false,
                                following = true,
                            ),
                        ),
                        onEvent = events::add,
                    )
                }
            }
        }
        rule.onNodeWithTag("marked-moments-card").assertIsDisplayed()
        rule.onNodeWithText("2 marked moments", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("Sam: Welcome to the design review.", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("Action item", useUnmergedTree = true).assertIsDisplayed()

        // Tap first moment row -> SeekToMoment.
        rule.onNodeWithContentDescription("Jump to marked moment at 00:04").performClick()
        // Tap remove on second moment -> RemoveMoment.
        rule.onNodeWithTag("marked-moment-remove-m2").performClick()
        // Collapse card -> rows hide.
        rule.onNodeWithTag("marked-moments-toggle").performClick()
        rule.onNodeWithTag("marked-moment-m1").assertDoesNotExist()
        // Player bar right-side bookmark button -> MarkCurrentMoment.
        rule.onNodeWithTag("player-mark-moment").assertIsDisplayed().performClick()

        assertEquals(
            listOf(
                NoteEvent.SeekToMoment(4_500L),
                NoteEvent.RemoveMoment("m2"),
                NoteEvent.MarkCurrentMoment,
            ),
            events,
        )
    }

    @Test fun noteRowDisplaysMomentCountWhenPositive() {
        rule.setContent {
            CassiniTheme {
                ProvideFixedFormat(Locale.US) {
                    NoteRow(
                        row = NoteRowUi(
                            id = "n1",
                            title = "Design review",
                            durationMs = 20_000L,
                            time = LocalTime.of(10, 0),
                            status = NoteStatusUi.Transcribed(speakers = 2, words = 50),
                            momentCount = 3,
                        ),
                        day = DayLabel.Today,
                        onAction = {},
                    )
                }
            }
        }
        rule.onNodeWithText("3", useUnmergedTree = true).assertIsDisplayed()
    }
}
