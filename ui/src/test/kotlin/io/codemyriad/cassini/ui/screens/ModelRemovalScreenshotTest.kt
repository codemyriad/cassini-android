package io.codemyriad.cassini.ui.screens

import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.codemyriad.cassini.ui.BoardTest
import io.codemyriad.cassini.ui.fixtures.BoardFixtures
import io.codemyriad.cassini.ui.format.ModelPartUi
import io.codemyriad.cassini.ui.settings.ModelStatusUi
import io.codemyriad.cassini.ui.settings.SettingsPage
import io.codemyriad.cassini.ui.settings.SettingsScreen
import io.codemyriad.cassini.ui.settings.SpeechModelUi
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * D117 (D-1347) evidence: a downloaded model row's "Remove…" menu (step 1) and HARMONY §7 confirmation 6 (step 2),
 * light and dark, over Settings › Transcription with Parakeet Ultra downloaded and in use.
 */
class ModelRemovalScreenshotTest : BoardTest() {
    @Test fun removeMenuLight() = menu(dark = false)

    @Test fun removeConfirmLight() = confirm(dark = false)

    @Test
    @Config(qualifiers = "+night")
    fun removeMenuDark() = menu(dark = true)

    @Test
    @Config(qualifiers = "+night")
    fun removeConfirmDark() = confirm(dark = true)

    private val state = BoardFixtures.settings.copy(speechChecking = false, speechModel = SpeechModelUi.PARAKEET)

    @Test fun cohereConfirmLight() = cohereConfirm(dark = false)

    @Test
    @Config(qualifiers = "+night")
    fun cohereConfirmDark() = cohereConfirm(dark = true)

    private fun cohereConfirm(dark: Boolean) {
        val ready = state.copy(cohereNano = ModelStatusUi.Ready)
        show(dark) { SettingsScreen(ready, {}, initialPage = SettingsPage.TRANSCRIPTION) }
        rule.mainClock.autoAdvance = true
        rule.onNodeWithContentDescription("Options for Cohere Transcribe 2 Nano").performScrollTo().performClick()
        rule.onNodeWithText("Remove…").performClick()
        settle()
        capture(if (dark) "dark" else "light", "d117-cohere-remove-confirm", window = true)
    }

    private fun menu(dark: Boolean) {
        show(dark) { SettingsScreen(state, {}, initialPage = SettingsPage.TRANSCRIPTION) }
        rule.onNodeWithContentDescription("Options for Parakeet Ultra").performClick()
        settle()
        capture(if (dark) "dark" else "light", "d117-remove-menu", window = true)
    }

    private fun confirm(dark: Boolean) {
        val speech = state.models.first { it.part == ModelPartUi.SPEECH }
        show(dark) { SettingsScreen(state.copy(removeConfirm = speech), {}, initialPage = SettingsPage.TRANSCRIPTION) }
        settle()
        capture(if (dark) "dark" else "light", "d117-remove-confirm", window = true)
    }

    private fun settle() {
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        rule.mainClock.advanceTimeBy(1_000)
    }
}
