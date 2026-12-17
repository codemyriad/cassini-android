// Composables are nouns in PascalCase; the numbers are the board values of docs/design/ui.md section 6.
@file:Suppress("FunctionNaming", "MagicNumber")

package io.codemyriad.zirmeto.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme
import kotlinx.coroutines.launch

/**
 * The app's bottom sheet: an M3 `ModalBottomSheet`, always fully expanded, with the 28 dp top corners, the surface
 * colour, the scrim token, no tonal elevation, the [DragHandle] and the navigation-bar insets. Screens give the content
 * its own padding (board 06: 10/12/20; board 04: 10/20/24 with a 16 dp gap); the handle already holds the top 10 dp.
 *
 * The keyboard: `imePadding` on the outer modifier puts the whole sheet above the IME, so a focused field stays above the keyboard.
 * The top of the sheet stays below the status bar and the display cutout ([SheetTopInsets]): when the open keyboard
 * leaves less space than the content needs, the sheet stops there and its content scrolls (each long sheet content
 * is a `verticalScroll` column). Without that limit, the Name a speaker sheet went up under the status bar.
 *
 * The sheet state stays inside (its API is experimental). To close the sheet from its content (an action row), call
 * [SheetHider.hide] on the content's parameter: the sheet slides down, then [onDismissRequest] runs and the screen
 * drops the sheet from its state. A swipe or a scrim tap also ends in [onDismissRequest].
 * [confirmDismiss] can defer hiding until an asynchronous choice is stored; it is called before the hide transition.
 * Beside the Library on a wide window ([LocalDetailPane]), the sheet rises from the bottom of the detail pane, at its
 * width.
 * Screenshot tests render the same content inline in `SheetBoardFrame` (test sources).
 */
@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun ZirmetoSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    followSheetOffset: Boolean = false,
    confirmDismiss: () -> Boolean = { true },
    content: @Composable ColumnScope.(SheetHider) -> Unit,
) {
    val c = ZirmetoTheme.colors
    val confirm by rememberUpdatedState(confirmDismiss)
    val state = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { it != SheetValue.Hidden || confirm() },
    )
    val scope = rememberCoroutineScope()
    val dismiss by rememberUpdatedState(onDismissRequest)
    val hider = remember(state, scope) {
        SheetHider {
            scope.launch { state.hide() }.invokeOnCompletion { if (!state.isVisible) dismiss() }
        }
    }
    val pane = LocalDetailPane.current
    val shape = ZirmetoTheme.shapes.sheet
    // Material places the surface below the outer modifier. Follow its offset at draw time
    // so the outline moves with the handle and the full height of the progress sheet.
    val edge = if (followSheetOffset) {
        Modifier.drawWithContent {
            drawContent()
            val width = 1.dp.toPx()
            translate(top = state.requireOffset()) {
                inset(width / 2) {
                    drawOutline(shape.createOutline(size, layoutDirection, this), c.overlayEdge, style = Stroke(width))
                }
            }
        }
    } else {
        Modifier.border(1.dp, c.overlayEdge, shape)
    }
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        // Outside the sheet's own measurement: the space for the sheet starts below the status bar, and beside the
        // Library it is the detail pane's width.
        modifier = modifier.windowInsetsPadding(SheetTopInsets).imePadding()
            .then(pane?.let { Modifier.padding(it) } ?: Modifier)
            .then(edge),
        sheetState = state,
        sheetMaxWidth = if (pane != null) Dp.Unspecified else BottomSheetDefaults.SheetMaxWidth,
        shape = shape,
        containerColor = c.sheetBackground,
        contentColor = c.ink,
        tonalElevation = 0.dp,
        scrimColor = c.scrim,
        dragHandle = { DragHandle() },
        contentWindowInsets = { WindowInsets.navigationBars },
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            content(hider)
        }
    }
}

/** The top of a [ZirmetoSheet] never goes above these insets: the status bar and the display cutout. */
private val SheetTopInsets: WindowInsets
    @Composable get() = WindowInsets.safeDrawing.only(WindowInsetsSides.Top)

/** Closes a [ZirmetoSheet] with its slide-down animation, then calls the sheet's `onDismissRequest`. */
fun interface SheetHider {
    fun hide()
}

/**
 * The sheet's drag handle: a 36 x 4 dp line2 bar (radius 2) 10 dp below the sheet's top edge. It is 14 dp tall in
 * layout, so the content below starts where the boards start it. The sheet adds the dismiss and expand actions.
 */
@Composable
fun DragHandle(modifier: Modifier = Modifier) {
    Column(modifier.padding(top = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier
                .size(width = 36.dp, height = 4.dp)
                .clip(ZirmetoTheme.shapes.track4)
                .background(ZirmetoTheme.colors.line2),
        )
    }
}

/** Raised inset for highlighted sheet content. Light sheets retain their original wash. */
@Composable
internal fun Modifier.sheetWell(): Modifier {
    val c = ZirmetoTheme.colors
    val well = background(c.sheetWash)
    return if (c.isDark) well.border(1.dp, c.line, ZirmetoTheme.shapes.row) else well
}

@Preview
@Composable
internal fun DragHandlePreview() {
    ZirmetoTheme {
        Column(
            Modifier
                .width(390.dp)
                .background(ZirmetoTheme.colors.surface),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            DragHandle()
            SheetSection("Save a copy")
        }
    }
}
