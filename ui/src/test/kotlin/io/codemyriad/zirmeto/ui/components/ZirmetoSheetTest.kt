package io.codemyriad.zirmeto.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.codemyriad.zirmeto.ui.theme.DarkColors
import io.codemyriad.zirmeto.ui.theme.LightColors
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Inline board frames cannot check the offset of a real Material modal window. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w390dp-h844dp-xhdpi")
class ZirmetoSheetTest {
    @get:Rule val rule = createComposeRule()

    @Test fun shortLightSheetHasAnOutlineAtItsSides() = checkOutline(180.dp, dark = false)

    @Test fun tallDarkSheetHasNoLineAcrossItsContent() = checkOutline(550.dp, dark = true)

    private fun checkOutline(height: Dp, dark: Boolean) {
        rule.setContent {
            ZirmetoTheme(darkTheme = dark) {
                ZirmetoSheet(onDismissRequest = {}) {
                    Box(Modifier.fillMaxWidth().height(height).testTag("sheet-body"))
                }
            }
        }
        val body = rule.onNodeWithTag("sheet-body").assertIsDisplayed().captureToImage().toPixelMap()
        val colors = if (dark) DarkColors else LightColors
        val edge = colors.overlayEdge.compositeOver(colors.sheetBackground)
        // A fixed outline cuts through the tall sheet and misses the short sheet entirely.
        val middle = body.height / 2
        for (y in middle / 2 until middle + middle / 2) {
            assertEquals("Unexpected line at row $y", colors.sheetBackground, body[body.width / 2, y])
        }
        for (x in listOf(0, body.width - 1)) {
            val pixel = body[x, middle]
            assertEquals(edge.red, pixel.red, 0.005f)
            assertEquals(edge.green, pixel.green, 0.005f)
            assertEquals(edge.blue, pixel.blue, 0.005f)
        }
    }
}
