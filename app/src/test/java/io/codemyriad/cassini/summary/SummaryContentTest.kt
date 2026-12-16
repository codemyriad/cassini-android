package io.codemyriad.cassini.summary

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.codemyriad.cassini.ui.R
import io.codemyriad.cassini.ui.note.SummaryDialog
import io.codemyriad.cassini.ui.note.SummaryStatus
import io.codemyriad.cassini.ui.theme.CassiniTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-rUS-w390dp-h844dp-xhdpi")
class SummaryContentTest {
    @get:Rule val rule = createComposeRule()

    @Test fun titleModelLimitsDescribeImportAndMemory() {
        assertEquals(R.string.ui_banner_import_no_space_title, modelLimitMessage(preview = false, disk = true))
        assertEquals(R.string.ui_banner_tx_memory_title, modelLimitMessage(preview = false, disk = false))
        assertEquals(R.string.ui_summary_disk, modelLimitMessage(preview = true, disk = true))
        assertEquals(R.string.ui_summary_limited, modelLimitMessage(preview = true, disk = false))
    }

    @Test fun generateCancelAndRegenerateKeepThePreviousAnswerAvailable() {
        val status = mutableStateOf<SummaryStatus?>(SummaryStatus.MISSING)
        val body = mutableStateOf<String?>(null)
        var copied = false
        rule.setContent {
            CassiniTheme(darkTheme = false) {
                SummaryDialog(
                    body.value,
                    status.value,
                    { status.value = SummaryStatus.PREPARING },
                    { status.value = null },
                    { copied = true },
                    { status.value = null },
                    { status.value = null },
                    stale = body.value != null,
                )
            }
        }
        rule.onNodeWithText("Settings").performClick()
        rule.onNodeWithText("Summarize").performClick()
        rule.onNodeWithText("Preparing").assertIsDisplayed()
        rule.onNodeWithText("Cancel").performClick()
        body.value = "Previous"
        rule.onNodeWithText("Regenerate").performClick()
        rule.onNodeWithText("speaker labels have changed", substring = true).assertIsDisplayed()
        status.value = SummaryStatus.RUNNING
        rule.onNodeWithText("Previous").assertIsDisplayed()
        rule.onNodeWithText("Copy").performClick()
        assertTrue(copied)
        status.value = SummaryStatus.INTERRUPTED
        rule.onNodeWithText("Interrupted").assertIsDisplayed()
        rule.onNodeWithText("Cancel").performClick()
        rule.onNodeWithText("Interrupted").assertDoesNotExist()
        status.value = SummaryStatus.LIMITED
        rule.onNodeWithText("Not enough free memory", substring = true).assertIsDisplayed()
    }
}
