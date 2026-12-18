package io.codemyriad.zirmeto.flows

import androidx.activity.BackEventCompat
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import io.codemyriad.zirmeto.MainActivity
import io.codemyriad.zirmeto.background.Background
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.data.models.ModelStatus
import io.codemyriad.zirmeto.flows.Flows.text
import io.codemyriad.zirmeto.flows.Flows.waitForUi
import io.codemyriad.zirmeto.flows.Flows.waitGone
import io.codemyriad.zirmeto.flows.Flows.waitShown
import io.codemyriad.zirmeto.nav.ListDetailSceneStrategy
import io.codemyriad.zirmeto.test.CiSmoke
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import io.codemyriad.zirmeto.ui.R as UiR

@CiSmoke
class SpeakerSettingsFlowTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Before fun setUp() = runBlocking {
        Background.grant()
        Flows.graph.ready.await()
        Background.reset()
    }

    @After fun tearDown() = runBlocking { Background.reset() }

    @Test fun settingsFromTheNameSheetReturnsToTheUnfinishedName() {
        assertTrue(
            "Run with --annotation CiSmoke or --arg emptyModelRoot=true to see the Settings link",
            Flows.graph.models.status.value[ModelPart.VOICES] != ModelStatus.Ready,
        )
        val title = "Voice settings return"
        runBlocking { Flows.import(Flows.meetingDocument(title)) }
        val row = hasContentDescription(title, substring = true)
        rule.waitShown(row)
        rule.onNode(row).performClick()
        val speaker = hasContentDescription(rule.text(UiR.string.ui_turn_name_action), substring = true) and
            hasContentDescription("Ada", substring = true)
        rule.waitShown(speaker)
        rule.onNode(speaker).performClick()
        val name = hasSetTextAction() and hasText("Ada")
        rule.waitShown(name)
        rule.onNode(name).performTextReplacement("Harper")
        val draft = hasSetTextAction() and hasText("Harper")
        rule.waitShown(draft)
        val settings = rule.text(UiR.string.ui_settings_title)
        val link = hasText(rule.text(UiR.string.ui_name_voices_off, settings))
        val voices = hasText(rule.text(UiR.string.ui_settings_voices)) and hasClickAction()
        fun followLink() {
            // The keyboard can move the sheet between measuring a glyph and tapping it.
            rule.onNode(link, useUnmergedTree = true).performScrollTo().performFirstLinkClick()
            rule.waitShown(voices)
            rule.waitGone(draft)
            rule.waitForUi("Settings never took focus") { rule.activity.hasWindowFocus() }
        }
        followLink()

        // During the preview the note is composed, but its modal must not take window focus.
        previewBack()
        try {
            // Side-by-side Library and detail share one scene. It does not settle
            // on a preview of the note until the gesture commits or is cancelled.
            val config = rule.activity.resources.configuration
            if (!ListDetailSceneStrategy.isWide(config.screenWidthDp, config.screenHeightDp)) {
                rule.waitShown(speaker)
                rule.onNode(draft).assertDoesNotExist()
            }
            assertTrue(rule.runOnUiThread { rule.activity.hasWindowFocus() })
        } finally {
            rule.runOnUiThread { rule.activity.onBackPressedDispatcher.dispatchOnBackCancelled() }
        }
        rule.waitGone(speaker)
        rule.waitShown(voices)
        rule.onNode(hasContentDescription(rule.text(UiR.string.ui_back))).performClick()
        rule.waitShown(draft)
        rule.waitGone(voices)

        followLink()
        previewBack()
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitShown(draft)
        rule.waitGone(voices)
        // The returning keyboard can move Save between touch lookup and dispatch. A stale
        // coordinate hits the scrim and dismisses the editor without saving the name.
        rule.onNode(hasText(rule.text(UiR.string.ui_sp_save)) and hasClickAction())
            .assertIsDisplayed()
            .assertIsEnabled()
            .performSemanticsAction(SemanticsActions.OnClick)
        rule.waitGone(draft)
        rule.waitShown(hasContentDescription("Harper", substring = true) and hasClickAction())
    }

    private fun previewBack() {
        rule.runOnUiThread {
            val dispatcher = rule.activity.onBackPressedDispatcher
            dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 600f, 0f, BackEventCompat.EDGE_LEFT))
            dispatcher.dispatchOnBackProgressed(BackEventCompat(200f, 600f, 0.6f, BackEventCompat.EDGE_LEFT))
        }
    }

    @Test fun settingsFromLibraryStillReturnsToAllMeetings() {
        val title = "Library settings return"
        runBlocking { Flows.import(Flows.meetingDocument(title)) }
        val row = hasContentDescription(title, substring = true)
        rule.waitShown(row)
        val settings = hasContentDescription(rule.text(UiR.string.ui_library_settings))
        rule.waitShown(settings)
        rule.onNode(settings).performClick()
        val back = hasContentDescription(rule.text(UiR.string.ui_back_to_library))
        rule.waitShown(back)
        rule.onNode(back).performClick()
        rule.waitShown(row)
        rule.waitShown(settings)
        rule.waitGone(back)
    }
}
