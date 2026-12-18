// Composables are nouns in PascalCase; the numbers are the board values of docs/design/ui.md sections 6 and 8.
@file:Suppress("FunctionNaming", "MagicNumber")

package io.codemyriad.zirmeto.ui.note

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.codemyriad.zirmeto.ui.R
import io.codemyriad.zirmeto.ui.components.Banner
import io.codemyriad.zirmeto.ui.components.FollowChip
import io.codemyriad.zirmeto.ui.components.IconButton44
import io.codemyriad.zirmeto.ui.components.PlaybackBar
import io.codemyriad.zirmeto.ui.components.SpeedControl
import io.codemyriad.zirmeto.ui.components.TopBarStyle
import io.codemyriad.zirmeto.ui.components.ZirmetoSnackbarHost
import io.codemyriad.zirmeto.ui.components.ZirmetoTopBar
import io.codemyriad.zirmeto.ui.components.screenContentWidth
import io.codemyriad.zirmeto.ui.theme.Glyph
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme

/**
 * The Note screen (boards 02 and 03; features.md section 3; ui.md section 8): one destination whose body follows
 * [NoteUiState.mode]. The header is the top bar or, while [NoteUiState.search] is set, the in-note search header;
 * system back then closes the search first ([NoteEvent.CloseSearch]) and only a second back leaves the screen
 * (the navigation in :app handles that one). The player sits at the bottom whenever [NoteUiState.playback] is set.
 *
 * Reading mode (board 03) is [ReadAndListenBody]; every other mode shows the top bar with the subtitle and the
 * body of [NoteModeBody] (board 02 and the modes without a board). The sheets and dialogs are [NoteOverlays].
 */
@Composable
fun NoteScreen(
    state: NoteUiState,
    onEvent: (NoteEvent) -> Unit,
    modifier: Modifier = Modifier,
    isCurrent: Boolean = true,
    summary: @Composable () -> Unit = {},
) {
    val search = state.search
    BackHandler(enabled = isCurrent && search != null) { onEvent(NoteEvent.CloseSearch) }
    val listState = rememberLazyListState()
    val draftListState = rememberLazyListState()
    val draftFollow = rememberSaveable(state.noteId) { mutableStateOf(true) }
    val draftMode = state.mode is NoteMode.Processing || state.mode is NoteMode.Paused ||
        (state.mode is NoteMode.Failed && !state.mode.overDocument) ||
        (state.mode is NoteMode.Queued && !state.mode.overDocument)
    val draftScrolled by remember { derivedStateOf { draftListState.pastTop() } }
    MeetingFindPosition(search != null, state.mode == NoteMode.Reading, listState, state.turns.firstOrNull()?.id)
    val scrolled by remember { derivedStateOf { listState.pastTop() } }
    Column(
        modifier
            .fillMaxSize()
            .background(ZirmetoTheme.colors.bg)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            // While the search is open, the keyboard pushes the transcript and the player up (ui.md section 9).
            .then(if (search != null) Modifier.imePadding() else Modifier)
            .screenContentWidth(),
    ) {
        NoteHeader(state, scrolled, draftMode && draftScrolled, onEvent)
        if (state.showSummary()) summary()
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            Column(Modifier.fillMaxSize()) {
                when (state.mode) {
                    NoteMode.Reading -> ReadAndListenBody(state, listState, onEvent)
                    else -> NoteModeBody(state, listState, draftListState, draftFollow, onEvent)
                }
            }
            NoteFloating(state, onEvent)
        }
        NotePlayer(state, onEvent)
    }
    // Predictive Back previews the note before Settings has popped. A sheet or dialog
    // would take window focus and cancel the gesture. The ViewModel keeps the edit.
    if (isCurrent) NoteOverlays(state, onEvent)
}

private fun LazyListState.pastTop(): Boolean = firstVisibleItemIndex > 0 || firstVisibleItemScrollOffset > 0

/** The player at the bottom. QA 25 Nov, as on iPhone: while Find has the keyboard up, it hides for the matches. */
@OptIn(ExperimentalLayoutApi::class) // WindowInsets.isImeVisible
@Composable
private fun NotePlayer(state: NoteUiState, onEvent: (NoteEvent) -> Unit) {
    val playback = state.playback ?: return
    if (state.search != null && WindowInsets.isImeVisible) return
    PlaybackBar(
        positionMs = playback.positionMs,
        durationMs = playback.durationMs,
        playing = playback.playing,
        onSeek = { onEvent(NoteEvent.Seek(it)) },
        onSkipBack = { onEvent(NoteEvent.Skip(forward = false)) },
        onSkipForward = { onEvent(NoteEvent.Skip(forward = true)) },
        onPlayPause = { onEvent(NoteEvent.PlayPause) },
        onSeekFinished = { onEvent(NoteEvent.SeekFinished) },
        speed = SpeedControl(playback.speed) { onEvent(NoteEvent.NextSpeed) },
        onMarkMoment = { onEvent(NoteEvent.MarkCurrentMoment) },
    )
}

/** Native header actions stay fixed; scrolling a draft removes its date and retains the divider. */
@Composable
private fun NoteHeader(state: NoteUiState, scrolled: Boolean, draftScrolled: Boolean, onEvent: (NoteEvent) -> Unit) {
    val search = state.search
    when {
        search != null -> TranscriptSearchHeader(search, onEvent)
        state.mode == NoteMode.Reading -> MeetingTopBar(state, scrolled, onEvent)
        else -> {
            NoteTopBar(state, onEvent, compact = draftScrolled)
            if (draftScrolled && state.mode !is NoteMode.Processing) HorizontalDivider(color = ZirmetoTheme.colors.line)
        }
    }
}

/**
 * What floats at the bottom of the content box: the Follow playback chip, 16 dp above the player, while playback runs
 * with auto-follow paused (only then does it resume by itself), and the snackbar host, above the chip while it shows.
 */
@Composable
private fun BoxScope.NoteFloating(state: NoteUiState, onEvent: (NoteEvent) -> Unit) {
    val playback = state.playback
    val chip = playback != null && !playback.following && playback.playing
    if (chip) {
        FollowChip(
            text = stringResource(R.string.ui_follow_playback),
            onClick = { onEvent(NoteEvent.FollowPlayback) },
            // The chip's 48 dp layout holds 8 dp of the 16 dp gap.
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 8.dp),
        )
    }
    ZirmetoSnackbarHost(
        spec = state.snackbar,
        onTimeout = { onEvent(NoteEvent.SnackbarTimeout) },
        onUndo = { onEvent(NoteEvent.SnackbarUndo) },
        // Without the player the box reaches the bottom of the window, so it keeps clear of the navigation bar.
        // Over the chip, the snackbar sits 8 dp above the chip's 48 dp layout (the host adds 24 dp of its own).
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .then(if (playback == null) Modifier.navigationBarsPadding() else Modifier)
            .then(if (chip) Modifier.padding(bottom = SnackbarOverChip) else Modifier),
    )
}

/** The chip's 8 dp gap and 48 dp layout, plus 8 dp, less the snackbar host's own 24 dp. */
private val SnackbarOverChip = 40.dp

/**
 * The top bar. Reading mode (board 03): no subtitle, Search ("Search in transcript", 21/1.8) and More ("Share and
 * more"). Every other mode (board 02): the subtitle "Today, 10:02 · 48:13" and More ("More actions").
 */
@Composable
private fun NoteTopBar(state: NoteUiState, onEvent: (NoteEvent) -> Unit, compact: Boolean) {
    val reading = state.mode == NoteMode.Reading
    val subtitle = state.subtitle?.takeUnless { compact }?.let { subtitleText(it) }
    ZirmetoTopBar(
        title = state.title,
        onBack = { onEvent(NoteEvent.Back) },
        backLabel = stringResource(R.string.ui_back_to_library),
        style = if (reading) TopBarStyle.Read else TopBarStyle.Note,
        subtitle = if (reading) null else subtitle,
    ) {
        if (reading) {
            IconButton44(
                glyph = Glyph.Search,
                contentDescription = stringResource(R.string.ui_note_search),
                onClick = { onEvent(NoteEvent.OpenSearch) },
                iconSize = 21.dp,
                stroke = 1.8f,
            )
        }
        IconButton44(
            glyph = Glyph.More,
            contentDescription = stringResource(
                if (reading) R.string.ui_note_share_more else R.string.ui_note_more_actions,
            ),
            onClick = { onEvent(NoteEvent.More) },
            stroke = 0f,
        )
    }
}

private fun NoteUiState.showSummary() = mode == NoteMode.Reading && search == null && turns.isNotEmpty()

/** Read & listen (board 03): the chips row, the banners (margin 16 horizontal, 10 below) and the transcript pane. */
@Composable
internal fun ColumnScope.ReadAndListenBody(
    state: NoteUiState,
    listState: LazyListState,
    onEvent: (NoteEvent) -> Unit,
) {
    val scrollingHeader = state.mode == NoteMode.Reading && state.search == null
    if (!scrollingHeader) {
        if (state.mode != NoteMode.Reading) state.chips?.let { NoteChipsRow(it, onEvent) }
        MeetingBanners(state, onEvent)
        MarkedMomentsCard(state.moments, onEvent)
    }
    TranscriptPane(
        turns = state.turns,
        activeWord = state.activeWord,
        anchor = state.playback?.anchor,
        search = state.search,
        following = state.playback?.let { it.following && it.playing } ?: false,
        followPaused = state.playback?.let { !it.following && it.playing } ?: false,
        listState = listState,
        onEvent = onEvent,
        modifier = Modifier.weight(1f),
        noWords = state.noWords,
        header = if (scrollingHeader) ({ MeetingHeader(state, onEvent) }) else null,
    )
}

/** Reading banners travel with their controls; other document modes keep them above the transcript. */
@Composable
internal fun MeetingBanners(state: NoteUiState, onEvent: (NoteEvent) -> Unit) {
    state.banners.forEach { spec ->
        Banner(
            spec = spec,
            onAction = { onEvent(NoteEvent.BannerAction(spec.id, it)) },
            modifier = Modifier
                .padding(start = 16.dp, end = 16.dp, bottom = 10.dp)
                .testTag("meeting-banner-${spec.id}"),
            onDismiss = { onEvent(NoteEvent.DismissBanner(spec.id)) },
        )
    }
}
