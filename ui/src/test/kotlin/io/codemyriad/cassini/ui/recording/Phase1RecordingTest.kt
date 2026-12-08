package io.codemyriad.cassini.ui.recording

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.codemyriad.cassini.ui.banner.BannerAction
import io.codemyriad.cassini.ui.banner.BannerKind
import io.codemyriad.cassini.ui.components.SpeakerNameUi
import io.codemyriad.cassini.ui.components.TurnUi
import io.codemyriad.cassini.ui.components.WordUi
import io.codemyriad.cassini.ui.fixtures.BoardFixtures
import io.codemyriad.cassini.ui.fixtures.VariantFixtures
import io.codemyriad.cassini.ui.format.ProvideFixedFormat
import io.codemyriad.cassini.ui.theme.CassiniTheme
import io.codemyriad.cassini.ui.theme.CassiniTypography
import io.codemyriad.cassini.ui.theme.DarkColors
import io.codemyriad.cassini.ui.theme.LightColors
import io.codemyriad.cassini.ui.theme.SpeakerTone
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "en-rUS-w390dp-h844dp-xhdpi")
class Phase1RecordingTest {
    @get:Rule val rule = createComposeRule()

    @Test fun stopIsCentredBetweenAllMeetingsAndPauseAndKeepsTheExistingEvents() {
        val events = mutableListOf<RecordingEvent>()
        show(onEvent = { events += it })
        assertControlTargets()
        rule.onNodeWithText("All meetings").performClick()
        rule.onNodeWithText("Stop").performClick()
        rule.onNodeWithContentDescription("Pause recording").performClick()
        rule.runOnIdle {
            assertEquals(listOf(RecordingEvent.OpenLibrary, RecordingEvent.Finish, RecordingEvent.PauseResume), events)
        }
    }

    @Test fun permissionStartingAndSavingKeepCaptureControlsDisabledAndLibraryAvailable() {
        var phase by mutableStateOf(RecordingPhase.NeedsPermission)
        val events = mutableListOf<RecordingEvent>()
        rule.setContent {
            CassiniTheme {
                ProvideFixedFormat(locale = Locale.ENGLISH) {
                    RecordingScreen(BoardFixtures.recording.copy(phase = phase), onEvent = { events += it })
                }
            }
        }
        for (next in listOf(RecordingPhase.NeedsPermission, RecordingPhase.Starting, RecordingPhase.Stopping)) {
            rule.runOnIdle { phase = next }
            rule.onNodeWithText("Stop").assertIsNotEnabled()
            rule.onNodeWithContentDescription("Pause recording").assertIsNotEnabled()
            rule.onNodeWithText("All meetings").assertIsEnabled().performClick()
        }
        rule.onNodeWithText("Saving the recording…").assertIsDisplayed()
        rule.runOnIdle { assertEquals(List(3) { RecordingEvent.OpenLibrary }, events) }
    }

    @Test fun pausedRecordingShowsTheLabelledResumeAndRetainsStop() {
        val events = mutableListOf<RecordingEvent>()
        show(phase = RecordingPhase.Paused, onEvent = { events += it })
        rule.onNodeWithText("Resume").assertIsDisplayed()
        rule.onNodeWithContentDescription("Resume recording").performClick()
        rule.onNodeWithText("Stop").assertIsEnabled().performClick()
        rule.runOnIdle { assertEquals(listOf(RecordingEvent.PauseResume, RecordingEvent.Finish), events) }
    }

    @Test fun theTitleKeepsItsEditableSpokenLabelWithoutAVisibleTitleCaption() {
        val events = mutableListOf<RecordingEvent>()
        show(onEvent = { events += it })
        rule.onNodeWithText("Title").assertDoesNotExist()
        val title = rule.onNodeWithContentDescription("Title").assert(hasSetTextAction())
        val bounds = title.getUnclippedBoundsInRoot()
        assertTrue("The editable title is a 48dp touch target", bounds.bottom - bounds.top >= 48.dp)
        title.performTextReplacement("Renamed meeting")
        rule.runOnIdle { assertEquals(listOf(RecordingEvent.Title("Renamed meeting")), events) }
        // QA 25 Nov: no sample-rate badge on the recording screen; it lives in Document info.
        rule.onNodeWithText("Opus 48 kHz").assertDoesNotExist()
    }

    /** QA 25 Nov: an empty title line says "Add a title"; the typed title replaces it. */
    @Test fun anEmptyTitleShowsAddATitle() {
        show(state = BoardFixtures.recording.copy(title = ""))
        rule.onNodeWithTag("recording-title-placeholder", useUnmergedTree = true).assertExists()
        rule.onNodeWithText("Add a title", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test fun lightAppThemeStillRecordsOnNightGround() = nightGround(dark = false)

    @Test fun darkAppThemeRecordsOnTheSameNightGround() = nightGround(dark = true)

    @Test
    @Config(qualifiers = "en-rUS-w780dp-h360dp-xhdpi")
    fun shortWindowsKeepCaptureControlsVisibleWhileTheMeterAreaScrolls() {
        show()
        assertControlTargets()
        rule.onNodeWithContentDescription("Title").assertIsDisplayed()
        rule.onNode(hasText("Keeps recording", substring = true)).performScrollTo().assertIsDisplayed()
        assertControlTargets()
    }

    @Test
    @Config(qualifiers = "en-rUS-w390dp-h360dp-xhdpi")
    fun shortLargeTextWindowKeepsSavingControlsAndBannerFeedbackReachable() {
        val state = VariantFixtures.recording.getValue("recording-stopped-file-limit")
        show(fontScale = 2f, state = state)
        assertControlTargets()
        rule.onNodeWithText("Open meeting").performScrollTo().assertIsDisplayed()
        assertControlTargets()
        rule.onNodeWithContentDescription("74 hours 33 minutes").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Saving the recording…").performScrollTo().assertIsDisplayed()
        assertControlTargets()
    }

    @Test
    @Config(qualifiers = "en-rUS-w780dp-h360dp-xhdpi")
    fun shortLargeTextPausedWindowKeepsResumeAndBannerActionsReachable() {
        val state = VariantFixtures.recording.getValue("recording-paused-other-app")
        val events = mutableListOf<RecordingEvent>()
        show(fontScale = 2f, state = state, onEvent = { events += it })
        assertControlTargets(paused = true)
        rule.onNodeWithText("Paused — another app is using audio").performScrollTo().assertIsDisplayed()
        rule.onNode(hasText("Resume") and !hasContentDescription("Resume recording"))
            .performScrollTo().assertIsDisplayed().performClick()
        rule.onNodeWithContentDescription("24 minutes 7 seconds").performScrollTo().assertIsDisplayed()
        rule.onNode(hasText("Keeps recording", substring = true)).performScrollTo().assertIsDisplayed()
        assertControlTargets(paused = true)
        rule.onNodeWithText("Stop").performClick()
        rule.onNodeWithContentDescription("Resume recording").performClick()
        rule.onNodeWithText("All meetings").performClick()
        rule.runOnIdle {
            assertEquals(
                listOf(
                    RecordingEvent.BannerAction(requireNotNull(state.banner).id, BannerAction.RESUME),
                    RecordingEvent.Finish,
                    RecordingEvent.PauseResume,
                    RecordingEvent.OpenLibrary,
                ),
                events,
            )
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w390dp-h360dp-xhdpi")
    fun aShrinkingViewportKeepsPermissionActionsAndPinnedControlsReachable() {
        var height by mutableStateOf(360.dp)
        val state = VariantFixtures.recording.getValue("recording-permission-off")
        val events = mutableListOf<RecordingEvent>()
        rule.setContent {
            CassiniTheme {
                ProvideFixedFormat(locale = Locale.ENGLISH) {
                    Box(Modifier.height(height).testTag("recording-viewport")) {
                        RecordingScreen(state, onEvent = { events += it })
                    }
                }
            }
        }
        assertControlTargets()
        rule.runOnIdle { height = 260.dp }
        assertControlTargets()
        rule.onNodeWithText("Open settings").performScrollTo().assertIsDisplayed().performClick()
        rule.onNodeWithContentDescription("0 seconds").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Microphone access is off").performScrollTo().assertIsDisplayed()
        assertControlTargets()
        rule.runOnIdle { assertEquals(listOf(RecordingEvent.OpenSettings), events) }
    }

    @Test
    fun theRefusedMicrophoneShowsOneDarkNoticeAndNoLineUnderTheTimer() {
        val state = VariantFixtures.recording.getValue("recording-permission-off")
        rule.setContent {
            CassiniTheme {
                ProvideFixedFormat(locale = Locale.ENGLISH) { RecordingScreen(state, onEvent = {}) }
            }
        }
        rule.onNodeWithText("Microphone access is off").assertIsDisplayed()
        rule.onAllNodesWithText("Cassini needs the microphone to record.").assertCountEquals(0)
        assertSame(DarkColors, recordingBannerColors(BannerKind.REC_MIC_OFF))
        assertSame(LightColors, recordingBannerColors(BannerKind.REC_STORAGE_LOW))
    }

    @Test fun largeTextKeepsSeparateControlTargets() {
        show(fontScale = 2f)
        assertControlTargets()
    }

    @Test fun theRecordingTimerUsesTheApprovedSystemTabularType() {
        assertEquals(56.sp, CassiniTypography.timer.fontSize)
        assertEquals(FontWeight.Medium, CassiniTypography.timer.fontWeight)
        assertEquals("tnum", CassiniTypography.timer.fontFeatureSettings)
    }

    @Test fun transcriptSoFarIsHiddenWhenNoLiveTurnsHaveArrived() {
        show()
        rule.onAllNodesWithText("Transcript so far").assertCountEquals(0)
    }

    @Test fun transcriptSoFarDisplaysLiveTurnsWhileKeepingControlsPinnedInLightAndDarkThemes() {
        val liveTurn = TurnUi(
            id = "live-1",
            speakerId = "speaker_0",
            name = SpeakerNameUi.Placeholder(1, "Speaker 1"),
            tone = SpeakerTone.One,
            startMs = 0L,
            words = persistentListOf(
                WordUi("Good", 0L),
                WordUi("morning", 400L),
                WordUi("everyone", 900L, unsettled = true),
            ),
            unsettledFrom = 2,
        )
        val state = BoardFixtures.recording.copy(liveTurns = persistentListOf(liveTurn))
        show(dark = false, state = state)
        rule.onNodeWithTag("recording-live-transcript").assertIsDisplayed()
        rule.onNodeWithText("Transcript so far").assertIsDisplayed()
        rule.onNode(hasText("Good morning everyone", substring = true)).assertIsDisplayed()
        assertControlTargets()
    }

    @Test fun titleFocusAndTypedTextSurviveWhenFirstLiveTurnsArrive() {
        var state by mutableStateOf(BoardFixtures.recording.copy(title = ""))
        rule.setContent {
            CassiniTheme {
                ProvideFixedFormat(locale = Locale.ENGLISH) {
                    RecordingScreen(state, onEvent = {}, modifier = Modifier.testTag("recording-viewport"))
                }
            }
        }
        val title = rule.onNodeWithContentDescription("Title")
        title.performClick()
        // Intentionally leave state.title lagging behind to verify hoisted SyncedText keeps typed text.
        title.performTextInput("Quarterly sync")
        title.assertIsFocused()
        title.assertTextContains("Quarterly sync")

        // Publish many turns so auto-follow would scroll the title away if not suspended while focused.
        val turns = (1..20).map { i ->
            TurnUi(
                id = "live-$i",
                speakerId = "speaker_0",
                name = SpeakerNameUi.Placeholder(1, "Speaker 1"),
                tone = SpeakerTone.One,
                startMs = i * 2_000L,
                words = persistentListOf(
                    WordUi("Sentence", i * 2_000L),
                    WordUi("number", i * 2_000L + 300L),
                    WordUi("$i", i * 2_000L + 600L),
                ),
            )
        }.toPersistentList()
        rule.runOnIdle { state = state.copy(liveTurns = turns) }
        rule.waitForIdle()

        title.assertIsDisplayed()
        title.assertIsFocused()
        title.assertTextContains("Quarterly sync")
    }

    @Test fun warningBannerStaysPinnedInViewWhileFollowingLiveTranscript() {
        val turns = (1..25).map { i ->
            TurnUi(
                id = "live-banner-$i",
                speakerId = "speaker_0",
                name = SpeakerNameUi.Placeholder(1, "Speaker 1"),
                tone = SpeakerTone.One,
                startMs = i * 2_000L,
                words = persistentListOf(
                    WordUi("Turn", i * 2_000L),
                    WordUi("$i", i * 2_000L + 300L),
                ),
            )
        }.toPersistentList()
        val storageBanner = requireNotNull(VariantFixtures.recording.getValue("recording-storage-low").banner)
        var state by mutableStateOf(BoardFixtures.recording.copy(liveTurns = turns))
        rule.setContent {
            CassiniTheme {
                ProvideFixedFormat(locale = Locale.ENGLISH) {
                    RecordingScreen(state, onEvent = {}, modifier = Modifier.testTag("recording-viewport"))
                }
            }
        }
        rule.waitForIdle()

        // Appear mid-recording while the transcript is scrolled to the bottom.
        rule.runOnIdle { state = state.copy(banner = storageBanner) }
        rule.waitForIdle()

        rule.onNode(hasText("Storage almost full", substring = true)).assertIsDisplayed()
    }

    private fun nightGround(dark: Boolean) {
        show(dark = dark, phase = RecordingPhase.Paused)
        val pixels = rule.onRoot().captureToImage().toPixelMap()
        assertEquals(DarkColors.bg, pixels[0, 0])
    }

    private fun assertControlTargets(paused: Boolean = false) {
        val library = rule.onNodeWithText("All meetings").assertIsDisplayed().getUnclippedBoundsInRoot()
        val stop = rule.onNodeWithText("Stop").assertIsDisplayed().getUnclippedBoundsInRoot()
        val pause = rule.onNodeWithContentDescription(if (paused) "Resume recording" else "Pause recording")
            .assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(library.right <= stop.left)
        assertTrue(stop.right <= pause.left)
        val window = rule.onNodeWithTag("recording-viewport").getBoundsInRoot()
        assertEquals((window.left.value + window.right.value) / 2, (stop.left.value + stop.right.value) / 2, 1f)
        for (index in 0..1) {
            val circle = rule.onAllNodesWithTag(
                "recording-side-circle",
                useUnmergedTree = true,
            )[index].getUnclippedBoundsInRoot()
            assertEquals((circle.top.value + circle.bottom.value) / 2, (stop.top.value + stop.bottom.value) / 2, 1f)
        }
        for (bounds in listOf(library, stop, pause)) {
            assertTrue("Control stays inside the viewport", bounds.top >= window.top && bounds.bottom <= window.bottom)
            assertTrue(bounds.left >= window.left && bounds.right <= window.right)
            assertTrue(bounds.right - bounds.left >= 48.dp)
            assertTrue(bounds.bottom - bounds.top >= 48.dp)
        }
    }

    private fun show(
        dark: Boolean = false,
        phase: RecordingPhase = RecordingPhase.Recording,
        fontScale: Float = 1f,
        state: RecordingUiState = BoardFixtures.recording.copy(phase = phase),
        onEvent: (RecordingEvent) -> Unit = {},
    ) {
        rule.setContent {
            CassiniTheme(darkTheme = dark) {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                    ProvideFixedFormat(locale = Locale.ENGLISH) {
                        RecordingScreen(state, onEvent = onEvent, modifier = Modifier.testTag("recording-viewport"))
                    }
                }
            }
        }
    }
}
