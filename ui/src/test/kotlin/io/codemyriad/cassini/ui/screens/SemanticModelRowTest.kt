package io.codemyriad.cassini.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.codemyriad.cassini.ui.BoardTest
import io.codemyriad.cassini.ui.settings.ModelStatusUi
import io.codemyriad.cassini.ui.settings.SemanticModelRow
import io.codemyriad.cassini.ui.settings.SemanticModelUi
import io.codemyriad.cassini.ui.settings.SettingsEvent
import org.junit.Assert.assertEquals
import org.junit.Test

class SemanticModelRowTest : BoardTest() {
    private val events = mutableListOf<SettingsEvent>()

    @Test fun downloadRequiresATap() {
        display(ModelStatusUi.NotDownloaded)
        rule.onNodeWithText("Download").performClick()
        assertEquals(listOf(SettingsEvent.DownloadSemantic), events)
    }

    @Test fun downloadShowsProgressAndCanBeCancelled() {
        display(ModelStatusUi.Downloading(46))
        rule.onNodeWithText("Downloading 46%").assertExists()
        rule.onNodeWithText("Cancel").performClick()
        assertEquals(listOf(SettingsEvent.CancelSemantic), events)
    }

    @Test fun onlyConfirmedRemovalDeletesTheBundle() {
        display(ModelStatusUi.Ready)
        openRemoval()
        rule.onNodeWithText("Cancel").performClick()
        assertEquals(emptyList<SettingsEvent>(), events)
        openRemoval()
        rule.onNodeWithText("Remove").performClick()
        assertEquals(listOf(SettingsEvent.RemoveSemantic), events)
    }

    private fun display(status: ModelStatusUi) {
        show { Column { SemanticModelRow(SemanticModelUi(status, 288733465), events::add) } }
        rule.mainClock.autoAdvance = true
    }

    private fun openRemoval() {
        rule.onNodeWithContentDescription("Options for Semantic search").performClick()
        rule.onNodeWithText("Remove…").performClick()
        rule.onNodeWithText("Remove Semantic search?").assertExists()
    }
}
