@file:Suppress("FunctionNaming", "MagicNumber") // Composables in PascalCase; dp values match docs/design/ui.md.

package io.codemyriad.cassini.ui.recording

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.codemyriad.cassini.ui.R
import io.codemyriad.cassini.ui.components.TurnHeader
import io.codemyriad.cassini.ui.components.TurnMode
import io.codemyriad.cassini.ui.components.TurnParagraph
import io.codemyriad.cassini.ui.components.TurnUi
import io.codemyriad.cassini.ui.components.display
import io.codemyriad.cassini.ui.theme.CassiniTheme
import io.codemyriad.cassini.ui.theme.DarkColors
import io.codemyriad.cassini.ui.theme.LocalCassiniColors

/**
 * Scrollable middle viewport of [RecordingScreen] once live transcription turns have arrived (D-1337).
 *
 * Uses a [LazyColumn] so long recordings (thousands of turns) stay linear and only compose visible turns,
 * auto-following the newest words while the reader is at the end (matching `RecorderLiveRoute` and `NoteModes`).
 * The "Transcript so far" section is wrapped in [DarkColors] because [RecordingScreen] is always dark in both
 * light and dark app themes.
 */
@Composable
internal fun RecordingMiddleWithTranscript(
    state: RecordingUiState,
    titleFocused: Boolean,
    headerContent: @Composable () -> Unit,
    meterContent: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    val turns = state.liveTurns
    val listState = rememberLazyListState()
    val lastWords = remember(turns) { turns.lastOrNull()?.words?.size ?: 0 }
    LaunchedEffect(turns.size, lastWords, titleFocused) {
        if (titleFocused) return@LaunchedEffect
        val info = listState.layoutInfo
        val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: -1
        if (info.totalItemsCount > 0 && lastVisible >= info.totalItemsCount - 2) {
            listState.animateScrollToItem(info.totalItemsCount - 1, Int.MAX_VALUE / 2)
        }
    }
    LazyColumn(
        modifier = modifier.testTag("recording-live-transcript"),
        state = listState,
        contentPadding = PaddingValues(bottom = 16.dp),
    ) {
        item(key = "title", contentType = "title") { headerContent() }
        item(key = "meter", contentType = "meter") { meterContent() }
        item(key = "live-transcript-header", contentType = "live-transcript-header") {
            LiveTranscriptHeader()
        }
        itemsIndexed(
            items = turns,
            key = { _, turn -> turn.id },
            contentType = { _, _ -> "live-turn" },
        ) { index, turn ->
            LiveRecordingTurn(turn = turn, first = index == 0)
        }
    }
}

@Composable
private fun LiveTranscriptHeader() {
    val rec = CassiniTheme.recording
    Column(Modifier.fillMaxWidth()) {
        HorizontalDivider(
            modifier = Modifier.padding(top = 4.dp, bottom = 12.dp),
            thickness = 1.dp,
            color = rec.line,
        )
        Text(
            text = stringResource(R.string.ui_tx_transcript),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 4.dp)
                .semantics { heading() },
            style = CassiniTheme.type.button,
            color = rec.text,
        )
    }
}

@Composable
private fun LiveRecordingTurn(turn: TurnUi, first: Boolean) {
    CompositionLocalProvider(
        LocalCassiniColors provides DarkColors,
        LocalContentColor provides DarkColors.ink,
    ) {
        Column(Modifier.padding(start = 4.dp, end = 4.dp, top = if (first) 0.dp else 10.dp)) {
            TurnHeader(
                name = turn.name.display(),
                tone = turn.tone,
                timeMs = turn.startMs,
                auto = turn.auto,
                onClick = null,
                continuation = turn.continuation,
                over = turn.over,
                crosstalk = turn.crosstalk,
            )
            TurnParagraph(
                words = turn.words,
                activeIndex = null,
                onWordTap = {},
                mode = TurnMode.Draft,
                unsettledFrom = turn.unsettledFrom,
            )
        }
    }
}
