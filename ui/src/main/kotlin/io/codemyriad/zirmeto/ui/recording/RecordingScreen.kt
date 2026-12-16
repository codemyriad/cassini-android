// Composables are nouns in PascalCase; the numbers are the board values of docs/design/ui.md sections 6 and 8.
@file:Suppress("FunctionNaming", "MagicNumber")

package io.codemyriad.zirmeto.ui.recording

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.codemyriad.zirmeto.ui.R
import io.codemyriad.zirmeto.ui.banner.BannerAction
import io.codemyriad.zirmeto.ui.banner.BannerKind
import io.codemyriad.zirmeto.ui.banner.BannerSpec
import io.codemyriad.zirmeto.ui.components.Banner
import io.codemyriad.zirmeto.ui.components.IconButton44
import io.codemyriad.zirmeto.ui.components.RecordingControls
import io.codemyriad.zirmeto.ui.components.RecordingStatus
import io.codemyriad.zirmeto.ui.components.RecordingTimer
import io.codemyriad.zirmeto.ui.components.SyncedText
import io.codemyriad.zirmeto.ui.components.TITLE_MAX_LENGTH
import io.codemyriad.zirmeto.ui.components.Waveform
import io.codemyriad.zirmeto.ui.components.rememberSyncedText
import io.codemyriad.zirmeto.ui.components.screenContentWidth
import io.codemyriad.zirmeto.ui.format.Durations
import io.codemyriad.zirmeto.ui.theme.ZirmetoColors
import io.codemyriad.zirmeto.ui.theme.ZirmetoIcon
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme
import io.codemyriad.zirmeto.ui.theme.DarkColors
import io.codemyriad.zirmeto.ui.theme.Glyph
import io.codemyriad.zirmeto.ui.theme.LightColors

/**
 * The Recording screen (board 01, features.md section 2; ui.md section 8). It is dark in both app themes: every
 * colour comes from `ZirmetoTheme.recording`. Banners keep their light tones, except "Microphone access is off",
 * which uses its dark tones (D104 §3, see [recordingBannerColors]).
 *
 * The editable title follows the status header inside the scrolling middle viewport. Title, banners,
 * timer, waveform and space hint scroll together so the pinned header and capture controls remain visible. Stop is the centre action,
 * All meetings is on the left and labelled Pause/Resume is on the right (L-48/L-49).
 *
 * The header chevron sends [RecordingEvent.Minimise]: the recording continues. System back is not handled here: the
 * navigation in :app pops `RecordingKey` with the predictive pop of ui.md section 9, and that pop minimises too.
 * The banner's "Open settings" sends [RecordingEvent.OpenSettings]; its other actions send
 * [RecordingEvent.BannerAction].
 *
 * The status shows only while the capture runs or is paused. While the capture starts and while it is saved, the
 * caption tells why ("Starting the microphone…", "Saving the recording…") and Pause and Stop are disabled. While the
 * microphone is refused or asked for there is no caption: the "Microphone access is off" notice says it (D104 §3).
 */
@Composable
fun RecordingScreen(
    state: RecordingUiState,
    onEvent: (RecordingEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val rec = ZirmetoTheme.recording
    Column(
        modifier
            .fillMaxSize()
            .background(rec.bg)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .screenContentWidth()
            .padding(start = 16.dp, top = 6.dp, end = 16.dp, bottom = 34.dp),
    ) {
        RecordingHeader(state, onEvent)
        RecordingMiddle(state, onEvent, Modifier.weight(1f).fillMaxWidth())
        val capturing = state.phase == RecordingPhase.Recording || state.phase == RecordingPhase.Paused
        MarkMomentPill(
            enabled = capturing,
            elapsedMs = state.elapsedMs,
            onClick = { onEvent(RecordingEvent.MarkMoment) },
            modifier = Modifier
                .align(Alignment.CenterHorizontally)
                .padding(bottom = 16.dp),
        )
        RecordingControls(
            paused = state.phase == RecordingPhase.Paused,
            onLibrary = { onEvent(RecordingEvent.OpenLibrary) },
            onPauseResume = { onEvent(RecordingEvent.PauseResume) },
            onFinish = { onEvent(RecordingEvent.Finish) },
            captureEnabled = capturing,
        )
    }
}

/**
 * D116 (D-1289, D-1290): "Mark a moment" pill button above the bottom recording controls, matching the iOS
 * always-dark recording layout. Disabled unless actively recording or paused, with haptic feedback on tap.
 */
@Composable
private fun MarkMomentPill(
    enabled: Boolean,
    elapsedMs: Long,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val rec = ZirmetoTheme.recording
    val haptic = LocalHapticFeedback.current
    val view = LocalView.current
    val announced = stringResource(R.string.ui_moments_marked_at_a11y, Durations.clock(elapsedMs))
    Row(
        modifier = modifier
            .testTag("recording-mark-moment")
            .heightIn(min = 48.dp)
            .alpha(if (enabled) 1f else 0.38f)
            .clip(CircleShape)
            .background(DarkColors.surface)
            .border(1.dp, rec.line, CircleShape)
            .clickable(
                enabled = enabled,
                role = Role.Button,
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    // Deprecated in API 36 in favour of live regions; the button speaks the new state at once on
                    // every API level, which a live region on a control that keeps its own label would not.
                    @Suppress("DEPRECATION")
                    view.announceForAccessibility(announced)
                    onClick()
                },
            )
            .padding(horizontal = 20.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ZirmetoIcon(Glyph.Bookmark, 16.dp, 1.8f, rec.text, contentDescription = null)
        Text(
            text = stringResource(R.string.ui_moments_mark_recording),
            style = ZirmetoTheme.type.body14,
            color = rec.text,
            maxLines = 1,
        )
    }
}

/** Title, alerts, meter, and optional live transcript share the bounded space between header and controls. */
@Composable
private fun RecordingMiddle(state: RecordingUiState, onEvent: (RecordingEvent) -> Unit, modifier: Modifier) {
    // Hoist title text state and focus tracking above the empty/live branch so arriving words never drop typed text
    // or keyboard focus, and suspend transcript auto-follow while the user is editing the title.
    val titleText = rememberSyncedText(state.title)
    val titleFocusRequester = remember { FocusRequester() }
    var titleFocused by remember { mutableStateOf(false) }
    var pendingRefocus by remember { mutableStateOf(false) }
    val hasLiveTurns = state.liveTurns.isNotEmpty()
    var prevHasLiveTurns by remember { mutableStateOf(hasLiveTurns) }
    if (hasLiveTurns != prevHasLiveTurns) {
        if (titleFocused) {
            pendingRefocus = true
        }
        prevHasLiveTurns = hasLiveTurns
    }
    LaunchedEffect(pendingRefocus) {
        if (pendingRefocus) {
            titleFocusRequester.requestFocus()
            pendingRefocus = false
        }
    }

    val titleContent: @Composable () -> Unit = {
        TitleField(
            text = titleText,
            onTitle = { onEvent(RecordingEvent.Title(it)) },
            focusRequester = titleFocusRequester,
            onFocusChanged = { titleFocused = it },
        )
    }

    if (hasLiveTurns) {
        Column(modifier) {
            state.banner?.let { spec ->
                RecordingBanner(spec = spec, onEvent = onEvent, modifier = Modifier.padding(top = 8.dp, bottom = 4.dp))
            }
            RecordingMiddleWithTranscript(
                state = state,
                titleFocused = titleFocused || pendingRefocus,
                headerContent = titleContent,
                meterContent = { RecordingMeter(state) },
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        }
        return
    }
    RecordingMiddleEmpty(
        state = state,
        titleContent = titleContent,
        onEvent = onEvent,
        modifier = modifier,
    )
}

@Composable
private fun RecordingMiddleEmpty(
    state: RecordingUiState,
    titleContent: @Composable () -> Unit,
    onEvent: (RecordingEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier) {
        val viewportHeight = maxHeight
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = viewportHeight),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.fillMaxWidth()) {
                titleContent()
                state.banner?.let { spec ->
                    RecordingBanner(spec = spec, onEvent = onEvent, modifier = Modifier.padding(top = 8.dp))
                }
            }
            RecordingMeter(state)
            Spacer(Modifier.height(0.dp))
        }
    }
}

@Composable
private fun RecordingBanner(spec: BannerSpec, onEvent: (RecordingEvent) -> Unit, modifier: Modifier = Modifier) {
    Banner(
        spec = spec,
        onAction = { action ->
            onEvent(
                if (action == BannerAction.OPEN_SETTINGS) {
                    RecordingEvent.OpenSettings
                } else {
                    RecordingEvent.BannerAction(spec.id, action)
                },
            )
        },
        modifier = modifier,
        colors = recordingBannerColors(spec.kind),
    )
}

/** Symmetric padding supplies a scrolling gap without moving the centred meter on tall windows. */
@Composable
private fun RecordingMeter(state: RecordingUiState) {
    val rec = ZirmetoTheme.recording
    Column(
        Modifier.fillMaxWidth().padding(vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        RecordingTimer(state.elapsedMs)
        Waveform(state.levels, running = state.phase == RecordingPhase.Recording)
        caption(state)?.let { text ->
            Text(
                text = text,
                modifier = Modifier.widthIn(max = 280.dp),
                style = ZirmetoTheme.type.body14,
                color = rec.text2,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/**
 * The palette a banner on the always-dark Recording screen is drawn with. "Microphone access is off" uses its dark
 * tones (D104 §3, strip 7: dark red wash, red title, light body, light Open settings pill); the other banners keep
 * their light tones.
 */
internal fun recordingBannerColors(kind: BannerKind): ZirmetoColors =
    if (kind == BannerKind.REC_MIC_OFF) DarkColors else LightColors

/**
 * The header row, 48 dp: Minimise (a 44 dp visual; the 48 dp layout overlaps 2 dp on each side, so the space
 * between the items is the board's) and the status, centred. There is no format badge (QA 25 Nov: "Opus 48 kHz" lives
 * in Document info, as on iPhone); an empty 44 dp slot balances Minimise.
 */
@Composable
private fun RecordingHeader(state: RecordingUiState, onEvent: (RecordingEvent) -> Unit) {
    val rec = ZirmetoTheme.recording
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton44(
            glyph = Glyph.ChevronDown,
            contentDescription = stringResource(R.string.ui_recording_minimise),
            onClick = { onEvent(RecordingEvent.Minimise) },
            modifier = Modifier.layout { measurable, constraints ->
                val placeable = measurable.measure(constraints)
                val slack = 2.dp.roundToPx()
                layout(placeable.width - 2 * slack, placeable.height) { placeable.place(-slack, 0) }
            },
            tint = rec.text,
        )
        when (state.phase) {
            RecordingPhase.Recording -> RecordingStatus(paused = false)
            RecordingPhase.Paused -> RecordingStatus(paused = true)
            else -> Box(Modifier)
        }
        Spacer(Modifier.width(44.dp))
    }
}

/**
 * The native editable title and pencil; its spoken label remains after removing the redundant visible label. An empty
 * title shows "Add a title" (QA 25 Nov).
 */
@Composable
private fun TitleField(
    text: SyncedText,
    onTitle: (String) -> Unit,
    focusRequester: FocusRequester,
    onFocusChanged: (Boolean) -> Unit,
) {
    val rec = ZirmetoTheme.recording
    val t = ZirmetoTheme.type
    val focus = LocalFocusManager.current
    val description = stringResource(R.string.ui_title_label)
    BasicTextField(
        value = text.value,
        onValueChange = { text.edit(it, TITLE_MAX_LENGTH, onTitle) },
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 4.dp, top = 18.dp, end = 4.dp)
            .focusRequester(focusRequester)
            .onFocusChanged { onFocusChanged(it.isFocused) }
            .semantics { contentDescription = description },
        textStyle = t.screenTitle.copy(fontSize = 20.sp, color = rec.text),
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.Sentences,
            imeAction = ImeAction.Done,
        ),
        keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
        singleLine = true,
        cursorBrush = SolidColor(rec.status),
        decorationBox = { inner ->
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .drawBehind {
                            val line = 1.dp.toPx()
                            drawRect(rec.line, Offset(0f, size.height - line), Size(size.width, line))
                        }
                        .padding(bottom = 7.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .weight(1f)
                            .padding(vertical = 4.dp),
                    ) {
                        if (text.value.text.isEmpty()) {
                            Text(
                                stringResource(R.string.ui_recording_title_placeholder),
                                style = t.screenTitle.copy(fontSize = 20.sp),
                                color = rec.text2,
                                maxLines = 1,
                                modifier = Modifier.testTag("recording-title-placeholder"),
                            )
                        }
                        inner()
                    }
                    ZirmetoIcon(Glyph.Pencil, 18.dp, 1.8f, rec.text2, null)
                }
            }
        },
    )
}

/**
 * The caption under the waveform: the hint while capturing, else why nothing is captured yet. None while the
 * microphone is refused or asked for: the "Microphone access is off" notice already says it (D104 §3).
 */
@Composable
private fun caption(state: RecordingUiState): String? = when (state.phase) {
    RecordingPhase.NeedsPermission -> null
    RecordingPhase.Starting -> stringResource(R.string.ui_recording_starting)
    RecordingPhase.Stopping -> stringResource(R.string.ui_recording_stopping)
    RecordingPhase.Recording, RecordingPhase.Paused -> when (val hint = state.hint) {
        is RecordingHint.Space -> Durations.spaceHint(hint.ms)
        null -> stringResource(R.string.ui_recording_hint)
    }
}
