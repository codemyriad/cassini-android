package io.codemyriad.cassini.recorder

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import io.codemyriad.cassini.recorder.RecorderLiveViewModelTest.Companion.ADDRESS
import io.codemyriad.cassini.recorder.RecorderLiveViewModelTest.Companion.FIRST
import io.codemyriad.cassini.recorder.RecorderLiveViewModelTest.Companion.NAME
import io.codemyriad.cassini.recorder.RecorderLiveViewModelTest.Companion.SECOND
import io.codemyriad.cassini.ui.theme.CassiniTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The live transcript screen over the real ViewModel (D-1275): status, time, source, draft turns, saving. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-rUS-w390dp-h844dp-xhdpi")
class RecorderLiveScreenTest {
    @get:Rule val rule = createComposeRule()

    private val board = RecorderLiveBoard()
    private val ports = RecorderLiveViewModelTest.FakeLivePorts(board)

    @Test fun screenDrawsTheLiveDraftAndItsStatus() {
        val viewModel = RecorderLiveViewModel(ports)
        rule.setContent {
            val state by viewModel.state.collectAsState()
            CassiniTheme(darkTheme = false) { RecorderLiveScreen(state, onBack = {}) }
        }
        rule.onNodeWithText("The recorder is not recording.").assertIsDisplayed()

        val id = board.begin(ADDRESS, NAME, 75_000, fresh = true)
        rule.waitForIdle()
        rule.onNodeWithText("From Voice recorder").assertIsDisplayed()
        rule.onNodeWithText("Words appear here a few seconds after they are spoken.").assertIsDisplayed()
        rule.onNodeWithTag("live-time").assertIsDisplayed()
        rule.onNodeWithTag("live-status").assert(hasStateDescription("Recording"))

        board.words(id, 9_000, FIRST + SECOND)
        rule.waitUntil { viewModel.state.value.turns.size == 2 }
        rule.waitForIdle()
        rule.onNodeWithTag("live-transcript").assertIsDisplayed()
        rule.onNodeWithText("Hello there.", substring = true).assertIsDisplayed()
        rule.onNodeWithText("How are you?", substring = true).assertIsDisplayed()

        board.saving(id)
        rule.waitForIdle()
        rule.onNodeWithText("Copying the end of the recording. Its meeting opens next.").assertIsDisplayed()
        rule.onNodeWithText("How are you?", substring = true).assertIsDisplayed()
        rule.onNodeWithTag("live-status").assert(hasStateDescription("Saving…"))
    }

    private fun hasStateDescription(text: String) =
        SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text)
}
