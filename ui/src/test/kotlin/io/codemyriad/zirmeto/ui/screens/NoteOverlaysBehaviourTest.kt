package io.codemyriad.zirmeto.ui.screens

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasImeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.input.ImeAction
import io.codemyriad.zirmeto.ui.fixtures.BoardFixtures
import io.codemyriad.zirmeto.ui.fixtures.VariantFixtures
import io.codemyriad.zirmeto.ui.format.FIXED_ZONE
import io.codemyriad.zirmeto.ui.format.ProvideFixedFormat
import io.codemyriad.zirmeto.ui.note.MergeEvent
import io.codemyriad.zirmeto.ui.note.NameSheetEvent
import io.codemyriad.zirmeto.ui.note.NoteDialog
import io.codemyriad.zirmeto.ui.note.NoteEvent
import io.codemyriad.zirmeto.ui.note.NoteScreen
import io.codemyriad.zirmeto.ui.note.NoteSheet
import io.codemyriad.zirmeto.ui.note.NoteUiState
import io.codemyriad.zirmeto.ui.note.ReadOnlyReason
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale

/**
 * The Note screen's own overlay mapping (NoteOverlays): each sheet and dialog opens in its window from the screen
 * state, and its controls reach the screen as the wrapped [NoteEvent]. The goldens draw the overlay content inline
 * (NoteOverlayFrame), so only these tests check the wrappers and the dismiss callbacks.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w390dp-h844dp-xhdpi")
class NoteOverlaysBehaviourTest {
    @get:Rule val rule = createComposeRule()

    private val events = mutableListOf<NoteEvent>()

    private fun show(state: NoteUiState) {
        rule.setContent {
            ZirmetoTheme(darkTheme = false) {
                ProvideFixedFormat(locale = Locale.ENGLISH, is24Hour = true, zone = FIXED_ZONE) {
                    NoteScreen(state, onEvent = { events += it })
                }
            }
        }
    }

    private fun withSheet(sheet: NoteSheet) = BoardFixtures.readAndListen.copy(sheet = sheet)

    private fun assertEvents(vararg expected: NoteEvent) = rule.runOnIdle { assertEquals(expected.toList(), events) }

    @Test fun theNameSheetWrapsItsEvents() {
        show(withSheet(NoteSheet.NameSpeaker(BoardFixtures.nameSpeaker)))
        rule.onNodeWithText("Save").performClick()
        rule.onNodeWithText("Cancel").performClick()
        assertEvents(NoteEvent.NameSheet(NameSheetEvent.SaveBlocked), NoteEvent.NameSheet(NameSheetEvent.Cancel))
    }

    @Test fun theMergeSheetPicksATarget() {
        show(withSheet(NoteSheet.Merge(VariantFixtures.merges.getValue("merge-sheet"))))
        rule.onNodeWithText("Speaker 4").performClick()
        assertEvents(NoteEvent.Merge(MergeEvent.PickTarget("s4")))
    }

    @Test fun theMergeConfirmationOpensOverTheSheet() {
        show(withSheet(NoteSheet.Merge(VariantFixtures.merges.getValue("merge-confirm-sealed"))))
        rule.onNodeWithText("Merge Speaker 3 into Paolo Ferri?").assertExists()
        rule.onNode(hasText("Merge") and hasClickAction()).performClick()
        rule.onNodeWithText("Cancel").performClick()
        assertEvents(NoteEvent.Merge(MergeEvent.Confirm), NoteEvent.Merge(MergeEvent.CancelConfirm))
    }

    @Test fun theVersionsSheetPicksAVersion() {
        show(withSheet(NoteSheet.Versions(VariantFixtures.versions)))
        rule.onNodeWithText("Version 1", substring = true).performClick()
        assertEvents(NoteEvent.PickVersion(0))
    }

    @Test fun documentInfoClosesTheSheet() {
        show(withSheet(NoteSheet.Info(VariantFixtures.info)))
        rule.onNodeWithText("Close").performClick()
        assertEvents(NoteEvent.DismissSheet)
    }

    @Test fun renameConfirmsTheNewTitle() {
        show(BoardFixtures.readAndListen.copy(dialog = NoteDialog.Rename(BoardFixtures.readAndListen.title)))
        rule.onNode(hasSetTextAction() and hasImeAction(ImeAction.Done)).performTextReplacement("Supplier call")
        rule.onNode(hasText("Save") and hasClickAction()).performClick()
        assertEvents(NoteEvent.RenameConfirmed("Supplier call"))
    }

    @Test fun aReadOnlyNoticeClosesAsADialog() {
        show(BoardFixtures.readAndListen.copy(dialog = NoteDialog.ReadOnly(ReadOnlyReason.JOB_PENDING)))
        rule.onNodeWithText("Wait until transcription finishes").assertExists()
        rule.onNodeWithText("Close").performClick()
        assertEvents(NoteEvent.DismissDialog)
    }

    @Test fun theStopAndTrashConfirmationConfirms() {
        show(BoardFixtures.transcribing.copy(dialog = NoteDialog.StopAndTrash))
        rule.onNode(hasText("Move to trash") and hasClickAction()).performClick()
        assertEvents(NoteEvent.ConfirmDialog)
    }
}
