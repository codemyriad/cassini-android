package io.codemyriad.zirmeto.ui.screens

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextLayoutResult
import io.codemyriad.zirmeto.ui.components.Highlighted
import io.codemyriad.zirmeto.ui.components.NoteRow
import io.codemyriad.zirmeto.ui.components.NoteRowAction
import io.codemyriad.zirmeto.ui.components.NoteStatusUi
import io.codemyriad.zirmeto.ui.fixtures.BoardFixtures
import io.codemyriad.zirmeto.ui.format.DayLabel
import io.codemyriad.zirmeto.ui.format.ModelPartUi
import io.codemyriad.zirmeto.ui.format.ProvideFixedFormat
import io.codemyriad.zirmeto.ui.library.DaySection
import io.codemyriad.zirmeto.ui.library.LibraryEvent
import io.codemyriad.zirmeto.ui.library.LibraryScreen
import io.codemyriad.zirmeto.ui.library.ProgressBannerUi
import io.codemyriad.zirmeto.ui.library.ProgressLine
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class Phase1LibraryTest {
    @get:Rule val rule = createComposeRule()

    private fun themed(locale: Locale = Locale.ENGLISH, content: @Composable () -> Unit) {
        rule.setContent {
            ZirmetoTheme {
                ProvideFixedFormat(locale = locale, content = content)
            }
        }
    }

    @Test fun searchAndTheHiddenHeadingStayPinnedWhileRowsScroll() {
        val rows = (0 until 40).map {
            BoardFixtures.supplier.copy(id = "meeting-$it", title = "Meeting $it")
        }.toImmutableList()
        val state = BoardFixtures.library.copy(sections = persistentListOf(DaySection(DayLabel.Today, rows)))
        themed { LibraryScreen(state, onEvent = {}) }
        rule.onNodeWithContentDescription("All meetings").assert(isHeading())
        rule.onAllNodesWithText("All meetings").assertCountEquals(0)
        rule.onAllNodesWithText("Notes").assertCountEquals(0)
        val bar = rule.onNodeWithTag("library-search-bar").getBoundsInRoot()
        val last = state.sections.last().rows.last().title
        rule.onNodeWithTag("library-list").performScrollToNode(hasContentDescription(last, substring = true))
        assertEquals(bar, rule.onNodeWithTag("library-search-bar").getBoundsInRoot())
        // QA 25 Nov: Trash is reached from Settings only; Settings is the one action beside search.
        rule.onNodeWithContentDescription("Trash").assertDoesNotExist()
        rule.onNodeWithTag("library-search-icon", useUnmergedTree = true).assertIsDisplayed()
        // Acceptance returns to index zero; the pinned Settings action is not a lazy item.
        rule.onNodeWithTag("library-list").performScrollToIndex(0)
        rule.onNode(hasContentDescription(rows.first().title, substring = true)).assertIsDisplayed()
        rule.onNodeWithContentDescription("Settings").assertIsDisplayed()
        rule.onAllNodesWithText("Transcription runs on this phone.").assertCountEquals(0)
        rule.onAllNodesWithText("Transcribing Weekly product sync").assertCountEquals(0)
    }

    @Test fun standaloneDownloadAndVerificationStayVisibleSpokenAndOpenable() {
        val download = ProgressBannerUi(null, null, null, 0.46f, ProgressLine.Downloading(ModelPartUi.SPEECH, 46))
        var state by mutableStateOf(BoardFixtures.library.copy(progress = download))
        val events = mutableListOf<LibraryEvent>()
        themed { LibraryScreen(state, onEvent = { events += it }) }
        fun card(line: String) = rule.onNode(hasContentDescription(line, substring = true))
        card("Downloading speech recognition — 46%")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
            .performClick()
        rule.runOnIdle {
            assertEquals(listOf(LibraryEvent.OpenProgress), events)
            // The stage changes without moving the percentage: verification must still be announced.
            state = state.copy(progress = download.copy(line = ProgressLine.Checking(46)))
        }
        card("Checking files — 46%").assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        rule.runOnIdle { state = state.copy(progress = download.copy(line = ProgressLine.Checking(80))) }
        card("Checking files — 80%").assertIsDisplayed()
        rule.runOnIdle { state = state.copy(progress = BoardFixtures.libraryProgress) }
        card("Downloading models").assertDoesNotExist()
        rule.onAllNodesWithText("Transcribing Weekly product sync").assertCountEquals(0)
    }

    @Test fun emptySearchEndsOnFocusLossAndRestoresNavigationActions() {
        lateinit var focus: FocusManager
        themed {
            focus = LocalFocusManager.current
            LibraryScreen(BoardFixtures.library, onEvent = {})
        }
        rule.onNode(hasSetTextAction()).performClick()
        rule.onNodeWithContentDescription("Close search").assertIsDisplayed()
        rule.runOnIdle { focus.clearFocus() }
        rule.onNodeWithContentDescription("Trash").assertDoesNotExist()
        rule.onNodeWithContentDescription("Settings").assertIsDisplayed()
        rule.onNodeWithContentDescription("Close search").assertDoesNotExist()
    }

    @Test fun systemBackClearsUnacknowledgedTextExactlyLikeTheCloseButton() {
        var state by mutableStateOf(BoardFixtures.library)
        lateinit var back: OnBackPressedDispatcher
        val events = mutableListOf<LibraryEvent>()
        themed {
            back = requireNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            // Deliberately withhold all ViewModel query acknowledgements until after Back.
            LibraryScreen(state, onEvent = { events += it })
        }
        val field = rule.onNode(hasSetTextAction())
        field.performClick().performTextInput("budget")
        rule.runOnIdle { back.onBackPressed() }
        field.assert(hasText(""))
        rule.onNodeWithContentDescription("Settings").assertIsDisplayed()
        rule.runOnIdle {
            assertEquals(LibraryEvent.ClearQuery, events.last())
            state = state.copy(query = "budget")
        }
        field.assert(hasText(""))
        rule.runOnIdle { state = state.copy(query = "") }
        field.assert(hasText(""))
        rule.onNodeWithContentDescription("Settings").assertIsDisplayed()
    }

    @Test fun emptySearchBackAndClearPreserveTheBarBoundsAndFocus() {
        var state by mutableStateOf(BoardFixtures.library)
        lateinit var back: OnBackPressedDispatcher
        val events = mutableListOf<LibraryEvent>()
        themed {
            back = requireNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            LibraryScreen(state, onEvent = {
                events += it
                when (it) {
                    is LibraryEvent.Query -> state = state.copy(query = it.text)
                    LibraryEvent.ClearQuery -> state = state.copy(query = "", results = null)
                    else -> Unit
                }
            })
        }
        val bar = rule.onNodeWithTag("library-search-bar").getBoundsInRoot()
        val field = rule.onNode(hasSetTextAction())
        field.performClick()
        rule.onNodeWithContentDescription("Close search").assertIsDisplayed()
        assertEquals(bar, rule.onNodeWithTag("library-search-bar").getBoundsInRoot())
        field.performTextInput("budget")
        rule.onNodeWithContentDescription("Clear search").performClick()
        field.assert(hasText("")).assertIsFocused()
        rule.onNodeWithContentDescription("Close search").assertIsDisplayed()
        rule.runOnIdle { back.onBackPressed() }
        rule.onNodeWithTag("library-search-icon", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(bar, rule.onNodeWithTag("library-search-bar").getBoundsInRoot())
        rule.runOnIdle { assertEquals(2, events.count { it == LibraryEvent.ClearQuery }) }
    }

    @Test
    @Config(qualifiers = "fr-rFR-w390dp-h844dp-xhdpi", fontScale = 1.5f)
    fun frenchSearchHintFitsWithoutShorteningItsAccessibleDescription() {
        themed(Locale.FRENCH) { LibraryScreen(BoardFixtures.library, onEvent = {}) }
        val field = rule.onNodeWithContentDescription("Rechercher dans toutes les réunions")
        field.assertIsDisplayed()
        val hint = rule.onNodeWithText("Rechercher", useUnmergedTree = true)
        val layouts = mutableListOf<TextLayoutResult>()
        val _ = hint.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
        assertFalse(layouts.single().isLineEllipsized(0))
        val bar = rule.onNodeWithTag("library-search-bar").getBoundsInRoot()
        field.performClick().performTextInput("budget")
        assertEquals(bar, rule.onNodeWithTag("library-search-bar").getBoundsInRoot())
    }

    /** QA 25 Nov: Import audio and Record hide while searching; they come back when the search ends. */
    @Test fun importAndRecordHideWhileSearching() {
        var state by mutableStateOf(BoardFixtures.library)
        themed { LibraryScreen(state, onEvent = {}) }
        rule.onNodeWithContentDescription("Record a new meeting").assertIsDisplayed()
        rule.runOnIdle { state = state.copy(query = "budget", results = persistentListOf(BoardFixtures.supplier)) }
        rule.onNodeWithContentDescription("Record a new meeting").assertDoesNotExist()
        rule.onNodeWithText("Import audio").assertDoesNotExist()
        rule.runOnIdle { state = state.copy(query = "", results = null) }
        rule.onNodeWithContentDescription("Record a new meeting").assertIsDisplayed()
    }

    @Test fun finishedRowsUseCountPillsAndKeepOnlySearchSnippets() {
        var row by mutableStateOf(
            BoardFixtures.supplier.copy(
                day = null,
                status = NoteStatusUi.Transcribed(1, 20),
                preview = Highlighted("Why the search matched"),
            ),
        )
        themed { NoteRow(row, DayLabel.Today, onAction = {}) }
        rule.onNodeWithText("1 speaker", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("Transcribed", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithText("Why the search matched", useUnmergedTree = true).assertDoesNotExist()
        rule.onNode(hasContentDescription("transcribed, 1 speaker", substring = true)).assertExists()
        rule.runOnIdle { row = row.copy(day = DayLabel.Today) }
        rule.onNodeWithText("Why the search matched", useUnmergedTree = true).assertIsDisplayed()
        rule.onNode(hasContentDescription("Why the search matched", substring = true)).assertExists()
        rule.runOnIdle { row = row.copy(status = NoteStatusUi.Transcribed(1, 0), preview = null) }
        rule.onNodeWithText("No speech", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("1 speaker", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun visibleEtaIsAvailableToTalkBackWithoutReplacingTheEstablishedStatusDescription() {
        var row by mutableStateOf(BoardFixtures.weeklySync.copy(transcriptionMinutes = 4))
        themed { NoteRow(row, DayLabel.Today, onAction = {}) }
        val node = rule.onNode(hasContentDescription("transcribing", substring = true))
        node.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Transcribing · 4 min"))
        val description = node.fetchSemanticsNode().config[SemanticsProperties.ContentDescription].single()
        assertTrue(description, description.endsWith(", transcribing"))
        rule.runOnIdle { row = row.copy(transcriptionMinutes = 0) }
        node.assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.StateDescription,
                "Transcribing, less than a minute left",
            ),
        )
    }

    @Test fun recoveryActionsRemainVisibleWithoutMiddleDots() {
        var row by mutableStateOf(BoardFixtures.supplier.copy(status = NoteStatusUi.Paused(60_000)))
        val actions = mutableListOf<NoteRowAction>()
        themed { NoteRow(row, DayLabel.Today, onAction = { actions += it }) }
        rule.onNodeWithText("Resume", useUnmergedTree = true).performClick()
        rule.onNodeWithText("· Resume", useUnmergedTree = true).assertDoesNotExist()
        rule.runOnIdle { row = row.copy(status = NoteStatusUi.Failed) }
        rule.onNodeWithText("Try again", useUnmergedTree = true).performClick()
        rule.runOnIdle { assertEquals(listOf(NoteRowAction.RESUME, NoteRowAction.TRY_AGAIN), actions) }
    }
}
