package io.codemyriad.zirmeto.ui.screens

import io.codemyriad.zirmeto.ui.BoardTest
import io.codemyriad.zirmeto.ui.fixtures.BoardFixtures
import io.codemyriad.zirmeto.ui.note.NoteScreen
import io.codemyriad.zirmeto.ui.note.SummaryDialog
import io.codemyriad.zirmeto.ui.note.SummaryEntry
import org.junit.Test
import org.robolectric.annotation.Config

class SummaryScreenshotTest : BoardTest() {
    @Test fun light() = summary(false)

    @Test
    @Config(qualifiers = "+night")
    fun dark() = summary(true)

    private fun summary(dark: Boolean) {
        board(if (dark) "dark" else "light", "meeting-summary", dark, window = true) {
            NoteScreen(BoardFixtures.readAndListen, {}) {
                SummaryEntry(null, {}, {})
                val body = "# Meeting Summary\n\n## Overview\nThe team agreed to start the pilot on Friday."
                SummaryDialog(body, null, {}, {}, {}, {}, {})
            }
        }
    }
}
