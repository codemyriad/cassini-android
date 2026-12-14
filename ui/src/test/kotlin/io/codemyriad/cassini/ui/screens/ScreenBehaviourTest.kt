package io.codemyriad.cassini.ui.screens

import android.view.View
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import io.codemyriad.cassini.ui.components.WordRef
import io.codemyriad.cassini.ui.components.turnText
import io.codemyriad.cassini.ui.fixtures.BoardFixtures
import io.codemyriad.cassini.ui.fixtures.VariantFixtures
import io.codemyriad.cassini.ui.fixtures.timedWords
import io.codemyriad.cassini.ui.format.FIXED_ZONE
import io.codemyriad.cassini.ui.format.ProvideFixedFormat
import io.codemyriad.cassini.ui.library.LibraryEvent
import io.codemyriad.cassini.ui.library.LibraryScreen
import io.codemyriad.cassini.ui.note.NoteEvent
import io.codemyriad.cassini.ui.note.NoteScreen
import io.codemyriad.cassini.ui.theme.CassiniTheme
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale

/**
 * What the Library and Read & listen send (features.md sections 1 and 3.3): a long press on a row, a word tap, and
 * system back, which closes the in-note search before the screen's own Back. Native graphics give the transcript
 * its real geometry, which the word tap needs.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w390dp-h844dp-xhdpi")
class ScreenBehaviourTest {
    @get:Rule val rule = createComposeRule()

    private lateinit var back: OnBackPressedDispatcher

    private fun setThemed(content: @Composable () -> Unit) {
        rule.setContent {
            back = requireNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            CassiniTheme(darkTheme = false) {
                ProvideFixedFormat(locale = Locale.ENGLISH, is24Hour = true, zone = FIXED_ZONE, content = content)
            }
        }
    }

    @Test fun aLongPressOnARowAsksForTheActionsSheet() {
        val events = mutableListOf<LibraryEvent>()
        setThemed { LibraryScreen(BoardFixtures.library, onEvent = { events += it }) }
        rule.onNode(hasContentDescription("Call with supplier,", substring = true) and hasClickAction())
            .performTouchInput { longClick() }
        rule.runOnIdle { assertEquals(listOf(LibraryEvent.LongPress(BoardFixtures.supplier.id)), events) }
    }

    @Test fun aWordTapAsksToPlayFromThatWord() {
        val events = mutableListOf<NoteEvent>()
        setThemed { NoteScreen(BoardFixtures.readAndListen, onEvent = { events += it }) }
        val paolo = BoardFixtures.readPaolo
        val paragraph = rule.onNode(hasText(turnText(paolo.words)))
        val index = 12
        val start = turnText(paolo.words.subList(0, index)).length + 1
        val centre = paragraph.textLayout().getBoundingBox(start + paolo.words[index].text.length / 2).center
        paragraph.performTouchInput { click(centre) }
        rule.runOnIdle { assertEquals(listOf(NoteEvent.WordTap(WordRef(paolo.id, index))), events) }
    }

    @Test fun backClosesTheSearchBeforeLeaving() {
        val events = mutableListOf<NoteEvent>()
        var state by mutableStateOf(VariantFixtures.read.getValue("read-search"))
        setThemed {
            NoteScreen(state, onEvent = {
                events += it
                if (it == NoteEvent.CloseSearch) state = state.copy(search = null)
            })
        }
        rule.runOnIdle { back.onBackPressed() }
        rule.runOnIdle { assertEquals(listOf<NoteEvent>(NoteEvent.CloseSearch), events) }
        // With the search closed the screen no longer takes system back: the navigation in :app pops the screen.
        rule.runOnIdle { assertEquals(false, back.hasEnabledCallbacks()) }
        rule.onNodeWithContentDescription("Back to all meetings").performClick()
        rule.runOnIdle { assertEquals(listOf(NoteEvent.CloseSearch, NoteEvent.Back), events) }
    }

    @Test fun theSearchHeaderBackButtonClosesTheSearch() {
        val events = mutableListOf<NoteEvent>()
        setThemed { NoteScreen(VariantFixtures.read.getValue("read-search"), onEvent = { events += it }) }
        rule.onNodeWithContentDescription("Close search").performClick()
        rule.runOnIdle { assertEquals(listOf<NoteEvent>(NoteEvent.CloseSearch), events) }
    }

    /**
     * New draft text scrolls only the draft below the compact status (docs/ui-fidelity.md, device follow-up 3): the
     * status stays in view, and the newest turn comes into view.
     */
    @Test fun newDraftTextKeepsTheStatusInView() = assertNewDraftTextKeepsTheStatusInView()

    /** The same on a 16:9 phone (the pixel_2 profile of the CI emulators), where the pinned status must leave space for the draft. */
    @Config(qualifiers = "w411dp-h731dp-xxhdpi")
    @Test
    fun newDraftTextKeepsTheStatusInViewOnA16By9Phone() = assertNewDraftTextKeepsTheStatusInView()

    @Config(qualifiers = "w360dp-h640dp-xhdpi")
    @Test
    fun newDraftTextKeepsTheStatusInViewOnASmallPhone() = assertNewDraftTextKeepsTheStatusInView()

    private fun assertNewDraftTextKeepsTheStatusInView() {
        val base = BoardFixtures.transcribing
        val many = (1..12).flatMap { n -> base.turns.map { it.copy(id = "${it.id}-$n") } }
        var state by mutableStateOf(base.copy(turns = many.toPersistentList()))
        setThemed { NoteScreen(state, onEvent = {}) }
        val newest = BoardFixtures.draftGiulia.copy(id = "newest", words = timedWords("Latest new sentence.", 0))
        rule.runOnIdle { state = state.copy(turns = (many + newest).toPersistentList()) }
        rule.onNodeWithText(turnText(newest.words)).assertIsDisplayed()
        rule.onNodeWithContentDescription("Stop and keep progress").assertIsDisplayed()
    }

    /** A document with no words shows the empty state on the Note screen (docs/ui-fidelity.md, follow-up 5). */
    @Test fun aDocumentWithNoWordsSaysSo() {
        val empty = BoardFixtures.readAndListen.copy(turns = persistentListOf(), noWords = true)
        setThemed { NoteScreen(empty, onEvent = {}) }
        rule.onNodeWithText("No speech").assertIsDisplayed()
        rule.onNodeWithText("No words were found in this recording.").assertIsDisplayed()
    }

    /** With playback paused a drag does not pause auto-follow, so no Follow playback chip appears and stays. */
    @Test fun aDragWithPlaybackPausedLeavesFollowingOn() {
        val events = mutableListOf<NoteEvent>()
        val base = BoardFixtures.readAndListen
        var state by mutableStateOf(base.copy(playback = base.playback?.copy(playing = false)))
        setThemed {
            NoteScreen(state, onEvent = {
                events += it
                if (it == NoteEvent.PauseFollowing) state = state.copy(playback = state.playback?.copy(following = false))
            })
        }
        rule.onNode(hasScrollAction()).performTouchInput { swipeUp() }
        rule.runOnIdle { assertEquals(emptyList<NoteEvent>(), events.filter { it == NoteEvent.PauseFollowing }) }
        rule.onNodeWithText("Follow playback").assertDoesNotExist()
    }

    @Test fun aDragDuringPlaybackPausesFollowingAndShowsTheChip() {
        val events = mutableListOf<NoteEvent>()
        var state by mutableStateOf(BoardFixtures.readAndListen)
        setThemed {
            NoteScreen(state, onEvent = {
                events += it
                if (it == NoteEvent.PauseFollowing) state = state.copy(playback = state.playback?.copy(following = false))
            })
        }
        rule.onNode(hasScrollAction()).performTouchInput { swipeUp() }
        rule.runOnIdle { assertTrue(NoteEvent.PauseFollowing in events) }
        rule.onNodeWithText("Follow playback").assertExists()
    }

    /**
     * Without a player (here Processing) the snackbar keeps clear of a 48 dp navigation bar: the box under the
     * top bar reaches the bottom of the window.
     */
    @Test fun theSnackbarKeepsClearOfTheNavigationBarWithoutAPlayer() {
        val snackbar = VariantFixtures.read.getValue("read-snackbar-saved").snackbar
        lateinit var view: View
        setThemed {
            view = LocalView.current
            NoteScreen(BoardFixtures.transcribing.copy(snackbar = snackbar), onEvent = {})
        }
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, NAV_BAR_PX))
            .build()
        rule.runOnUiThread { ViewCompat.dispatchApplyWindowInsets(view, insets) }
        rule.waitForIdle()
        val root = rule.onRoot().getBoundsInRoot()
        val bar = rule.onNodeWithText("Saved", substring = true).getBoundsInRoot()
        val gap = root.bottom - bar.bottom
        assertTrue("the snackbar is $gap above the window bottom", gap >= NAV_BAR_DP.dp + SNACKBAR_MARGIN_DP.dp)
    }

    private fun SemanticsNodeInteraction.textLayout(): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        val _ = fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(results)
        return results.single()
    }

    private companion object {
        /** 48 dp at xhdpi. */
        const val NAV_BAR_PX = 96
        const val NAV_BAR_DP = 48
        const val SNACKBAR_MARGIN_DP = 16
    }
}
