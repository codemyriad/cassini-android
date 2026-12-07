@file:Suppress("FunctionNaming", "MagicNumber") // Composables in PascalCase; dp layout values of the draft (ui.md 11).

package io.codemyriad.cassini.recorder

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.codemyriad.cassini.R
import io.codemyriad.cassini.nav.NoteKey
import io.codemyriad.cassini.nav.ScreenNavigator
import io.codemyriad.cassini.ui.components.IconButton44
import io.codemyriad.cassini.ui.components.TurnHeader
import io.codemyriad.cassini.ui.components.TurnMode
import io.codemyriad.cassini.ui.components.TurnParagraph
import io.codemyriad.cassini.ui.components.TurnUi
import io.codemyriad.cassini.ui.components.display
import io.codemyriad.cassini.ui.format.Durations
import io.codemyriad.cassini.ui.format.Spoken
import io.codemyriad.cassini.ui.theme.CassiniTheme
import io.codemyriad.cassini.ui.theme.Glyph

/**
 * The live transcript destination (D-1275): [RecorderLiveScreen] over [RecorderLiveViewModel]. When the recording is
 * saved, its meeting replaces this screen, so Back from the meeting returns to the Recorder screen.
 */
@Composable
fun RecorderLiveRoute(viewModel: RecorderLiveViewModel, navigator: ScreenNavigator, modifier: Modifier = Modifier) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(viewModel, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            viewModel.effects.collect { effect ->
                when (effect) {
                    is RecorderLiveEffect.OpenNote -> {
                        navigator.close()
                        navigator.open(NoteKey(effect.noteId))
                    }
                }
            }
        }
    }
    RecorderLiveScreen(state, onBack = navigator::close, modifier = modifier)
}

/**
 * The live transcript of the recorder's recording, laid out as the meeting while it is transcribed: a header with the
 * live status and the recorder's time, "From {recorder}", then the draft turns (speaker header and paragraph, the last
 * words lighter while they can still change), following the newest words. There is no Pause or Stop: the recorder
 * records, so the hint says to stop it there.
 */
@Composable
internal fun RecorderLiveScreen(state: RecorderLiveUiState, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val colors = CassiniTheme.colors
    Column(
        modifier.fillMaxSize().background(colors.bg).windowInsetsPadding(WindowInsets.safeDrawing)
            // As the other screens (architecture.md section 6): at most 560 dp wide, centred on a wide window.
            .fillMaxWidth().wrapContentWidth(Alignment.CenterHorizontally).widthIn(max = 560.dp).fillMaxWidth(),
    ) {
        LiveHeader(state, onBack)
        state.deviceName?.let { name ->
            Text(
                stringResource(R.string.recorder_live_source, name),
                Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                style = CassiniTheme.type.body14,
                color = colors.text2,
            )
        }
        LiveTranscript(state, Modifier.weight(1f).fillMaxWidth())
        Text(
            stringResource(hintOf(state.status)),
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
            style = CassiniTheme.type.body14,
            color = colors.text2,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun LiveHeader(state: RecorderLiveUiState, onBack: () -> Unit) {
    val colors = CassiniTheme.colors
    Row(
        Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton44(
            glyph = Glyph.Back,
            contentDescription = stringResource(R.string.recorder_back),
            onClick = onBack,
            tint = colors.ink,
        )
        LiveStatus(state.status)
        val showTime = state.status != RecorderLiveStatus.WAITING && state.status != RecorderLiveStatus.ENDED
        if (showTime) {
            val spoken = Spoken.duration(state.recordingMs)
            Text(
                Durations.clock(state.recordingMs),
                Modifier.width(72.dp).testTag("live-time").clearAndSetSemantics { contentDescription = spoken },
                style = CassiniTheme.type.label14,
                color = colors.text2,
                textAlign = TextAlign.End,
            )
        } else {
            Spacer(Modifier.width(72.dp))
        }
    }
}

/** The live dot (red while the recorder records) and the status word, announced politely when it changes. */
@Composable
private fun LiveStatus(status: RecorderLiveStatus) {
    val colors = CassiniTheme.colors
    val label = stringResource(R.string.recorder_live_status_label)
    val text = stringResource(statusOf(status))
    val recording = status == RecorderLiveStatus.RECORDING
    Row(
        Modifier.testTag("live-status").clearAndSetSemantics {
            contentDescription = label
            stateDescription = text
            liveRegion = LiveRegionMode.Polite
        },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(10.dp).background(
                if (recording) CassiniTheme.recording.status else colors.text2,
                CircleShape,
            ),
        )
        Text(text, style = CassiniTheme.type.label14, color = if (recording) colors.ink else colors.text2)
    }
}

/** The draft turns; the list follows the newest words while its end is on screen, as the meeting's draft does. */
@Composable
private fun LiveTranscript(state: RecorderLiveUiState, modifier: Modifier) {
    val turns = state.turns
    if (turns.isEmpty()) {
        Box(modifier.padding(horizontal = 32.dp), contentAlignment = Alignment.Center) {
            Text(
                stringResource(emptyOf(state.status)),
                style = CassiniTheme.type.body16,
                color = CassiniTheme.colors.text2,
                textAlign = TextAlign.Center,
            )
        }
        return
    }
    val list = rememberLazyListState()
    val lastWords = remember(turns) { turns.last().words.size }
    LaunchedEffect(turns.size, lastWords) {
        val info = list.layoutInfo
        val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: -1
        // Follow only while the reader is at the end (the previous last turn is visible), not while they read back.
        if (lastVisible >= info.totalItemsCount - 2) list.animateScrollToItem(turns.lastIndex, Int.MAX_VALUE / 2)
    }
    LazyColumn(
        modifier.testTag("live-transcript"),
        state = list,
        contentPadding = PaddingValues(top = 8.dp, bottom = 16.dp),
    ) {
        itemsIndexed(turns, key = { _, turn -> turn.id }) { index, turn -> LiveTurn(turn, first = index == 0) }
    }
}

@Composable
private fun LiveTurn(turn: TurnUi, first: Boolean) {
    Column(Modifier.padding(start = 20.dp, end = 20.dp, top = if (first) 0.dp else 14.dp)) {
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

private fun statusOf(status: RecorderLiveStatus): Int = when (status) {
    RecorderLiveStatus.WAITING -> R.string.recorder_live_status_waiting
    RecorderLiveStatus.RECORDING -> R.string.recorder_live_status_recording
    RecorderLiveStatus.RECONNECTING -> R.string.recorder_live_status_reconnecting
    RecorderLiveStatus.SAVING -> R.string.recorder_live_status_saving
    RecorderLiveStatus.SAVED -> R.string.recorder_live_status_saved
    RecorderLiveStatus.ENDED -> R.string.recorder_live_status_ended
}

private fun hintOf(status: RecorderLiveStatus): Int = when (status) {
    RecorderLiveStatus.RECORDING, RecorderLiveStatus.RECONNECTING -> R.string.recorder_live_hint_recording
    RecorderLiveStatus.SAVING, RecorderLiveStatus.SAVED -> R.string.recorder_live_hint_saving
    RecorderLiveStatus.WAITING, RecorderLiveStatus.ENDED -> R.string.recorder_live_hint_idle
}

private fun emptyOf(status: RecorderLiveStatus): Int = when (status) {
    RecorderLiveStatus.WAITING, RecorderLiveStatus.ENDED -> R.string.recorder_live_empty_idle
    else -> R.string.recorder_live_empty_recording
}
