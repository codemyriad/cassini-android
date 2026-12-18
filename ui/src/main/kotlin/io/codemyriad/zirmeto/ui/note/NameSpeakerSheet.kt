// Composables are nouns in PascalCase; the numbers are the board values of docs/design/ui.md section 8.
@file:Suppress("FunctionNaming", "MagicNumber")

package io.codemyriad.zirmeto.ui.note

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import io.codemyriad.zirmeto.ui.R
import io.codemyriad.zirmeto.ui.components.Avatar
import io.codemyriad.zirmeto.ui.components.DISABLED_ALPHA
import io.codemyriad.zirmeto.ui.components.LikelyTag
import io.codemyriad.zirmeto.ui.components.NAME_MAX_LENGTH
import io.codemyriad.zirmeto.ui.components.PrimaryButton
import io.codemyriad.zirmeto.ui.components.SecondaryButton
import io.codemyriad.zirmeto.ui.components.SecondaryButtonSize
import io.codemyriad.zirmeto.ui.components.TextButton
import io.codemyriad.zirmeto.ui.components.ZirmetoSheet
import io.codemyriad.zirmeto.ui.components.ZirmetoTextField
import io.codemyriad.zirmeto.ui.components.display
import io.codemyriad.zirmeto.ui.components.firstGrapheme
import io.codemyriad.zirmeto.ui.components.overhang
import io.codemyriad.zirmeto.ui.components.touchTarget
import io.codemyriad.zirmeto.ui.format.Durations
import io.codemyriad.zirmeto.ui.format.LocalFormat
import io.codemyriad.zirmeto.ui.theme.Glyph
import io.codemyriad.zirmeto.ui.theme.SpeakerTone
import io.codemyriad.zirmeto.ui.theme.ZirmetoIcon
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme

/**
 * The Name a speaker sheet (board 04; features.md section 4) in its [ZirmetoSheet] window. Every control sends a
 * [NameSheetEvent]; a swipe or a scrim tap sends [onDismiss]. The ViewModel's `SpeakerNaming` reducer owns the
 * state, so the field shows [NameSheetUi.name] as given.
 */
@Composable
fun NameSpeakerSheet(ui: NameSheetUi, onEvent: (NameSheetEvent) -> Unit, onDismiss: () -> Unit) {
    val dialogTitle = stringResource(R.string.ui_sp_dialog_a11y)
    ZirmetoSheet(onDismissRequest = onDismiss) {
        val view = LocalView.current
        SideEffect {
            generateSequence(view.parent) { it.parent }
                .filterIsInstance<DialogWindowProvider>()
                .firstOrNull()
                ?.window
                ?.let { window ->
                    window.setTitle(dialogTitle)
                    window.attributes = window.attributes.apply { title = dialogTitle }
                }
        }
        NameSpeakerSheetContent(ui, onEvent)
    }
}

/**
 * The sheet's content, also drawn inline in screenshots (`SheetBoardFrame`): padding 16 (below the handle) / 20 /
 * 24 with a 16 dp gap. The speaker row (D112 / L-86, with more than one speaker), the header (title, speaking time,
 * Play sample), the quote, the Name field and its question, the saved voices card, "Not <name>?", Remember, Background
 * voice, and the footer (Merge into…, Cancel, Save). When the content does not fit above the keyboard, the part above
 * the footer scrolls and the footer stays in view.
 *
 * With Background voice on, the Name field shows "Not needed for a background voice" and is disabled, as are the
 * saved voices and "Merge into…"; Remember, the questions and "Not <name>?" are hidden, so no voiceprint is kept.
 *
 * Save with a question open ([SaveState.BLOCKED_BY_QUESTION]) looks enabled. A press (or IME Done) sends
 * [NameSheetEvent.SaveBlocked], moves focus to the question, which then reports "Answer the question above first"
 * through its polite live region, and pulses the card's border once (the system animator scale applies, so with
 * animations off there is no pulse).
 */
@Composable
@Suppress("LongMethod") // One column of board 04, top to bottom.
fun NameSpeakerSheetContent(ui: NameSheetUi, onEvent: (NameSheetEvent) -> Unit, modifier: Modifier = Modifier) {
    val questionFocus = remember { FocusRequester() }
    var pulses by remember { mutableIntStateOf(0) }
    val question = question(ui)
    val blocked = {
        onEvent(NameSheetEvent.SaveBlocked)
        if (question != null) {
            pulses++
            questionFocus.requestFocus()
        }
    }
    val save = {
        when (ui.save) {
            SaveState.ENABLED -> onEvent(NameSheetEvent.Save)
            SaveState.BLOCKED_BY_QUESTION -> blocked()
            SaveState.DISABLED -> Unit
        }
    }
    // The footer stays below the scrolling part, so Cancel and Save stay above the keyboard also when the
    // content is taller than the space above it (large font scales). When everything fits, the layout is board 04's.
    Column(modifier) {
        if (ui.speakers.isNotEmpty()) {
            SpeakerRow(
                ui.speakers,
                ui.speakerId,
                onSelect = { onEvent(NameSheetEvent.SelectSpeaker(it)) },
                modifier = Modifier.padding(top = 8.dp),
            )
        }
        Column(
            Modifier
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, top = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Each speaker of the row has its own form: a fresh field, so text typed for one never reaches another.
            key(ui.speakerId) { FormFields(ui, onEvent, question, pulses, questionFocus, save) }
        }
        // Bottom 25: board 04's Cancel is 50 dp tall (a content-box border) and centres Save in its row. Top 16: the
        // gap of the column above.
        Footer(
            ui,
            onEvent,
            onSave = save,
            onBlocked = blocked,
            modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 25.dp),
        )
    }
}

/**
 * The fields of one speaker's form, top to bottom (see [NameSpeakerSheetContent]): header, quote, Name, the question,
 * saved voices, "Not <name>?", Remember and Background voice.
 */
@Composable
@Suppress("LongParameterList", "LongMethod") // The form with its question hooks and Save from IME Done.
private fun FormFields(
    ui: NameSheetUi,
    onEvent: (NameSheetEvent) -> Unit,
    question: Question?,
    pulses: Int,
    questionFocus: FocusRequester,
    save: () -> Unit,
) {
    val background = ui.canBackground && ui.background
    SheetHeader(ui, onEvent)
    if (ui.quote.isNotBlank()) SpeakerQuote(ui.quote)
    ZirmetoTextField(
        value = if (background) "" else ui.name,
        onValueChange = { onEvent(NameSheetEvent.NameChanged(it)) },
        label = stringResource(R.string.ui_sp_name),
        enabled = !background,
        placeholder = if (background) stringResource(R.string.ui_bg_name_placeholder) else null,
        showFocus = if (ui.nameFieldFocused && !background) true else null,
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.Words,
            imeAction = ImeAction.Done,
        ),
        // Board 04 sets the 13 sp label in a 16 px line box (19.5 dp): 3 dp more than Android's own line.
        modifier = Modifier.padding(top = 3.dp).alpha(if (background) BACKGROUND_FIELD_ALPHA else 1f),
        keyboardActions = KeyboardActions(onDone = { save() }),
        maxLength = NAME_MAX_LENGTH,
        containerColor = ZirmetoTheme.colors.sheetField,
    )
    if (question != null && !background) {
        QuestionCard(question, pulses, onEvent, Modifier.focusRequester(questionFocus))
    }
    if (ui.voices.isNotEmpty()) VoicesCard(ui, onEvent, enabled = !background)
    ui.notName?.takeIf { !background }?.let { name ->
        // The text button's 14 dp padding hangs into the sheet padding, so its text starts at the content edge.
        TextButton(
            text = stringResource(R.string.ui_name_not, name),
            onClick = { onEvent(NameSheetEvent.NotName) },
            modifier = Modifier.offset(x = (-14).dp),
        )
    }
    if (!background) RememberVoiceCard(ui, rememberSubtitle(ui, onEvent), onEvent)
    if (ui.canBackground) BackgroundVoiceCard(ui, onEvent)
}

/** The speaker in ink and speaking time precede the field; sampling keeps its existing action. */
@Composable
private fun SheetHeader(ui: NameSheetUi, onEvent: (NameSheetEvent) -> Unit) {
    val c = ZirmetoTheme.colors
    val label = ui.label.display()
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                text = label,
                modifier = Modifier.semantics { heading() },
                style = ZirmetoTheme.type.sheetTitle,
                color = c.ink,
            )
            Text(
                text = Durations.speaksFor(ui.speakingMs),
                style = ZirmetoTheme.type.caption,
                color = c.text2,
            )
        }
        PlaySampleButton(
            sampling = ui.sampling,
            enabled = ui.canSample || ui.sampling,
            onClick = { onEvent(if (ui.sampling) NameSheetEvent.StopSample else NameSheetEvent.PlaySample) },
        )
    }
}

/**
 * Play sample: a 44 dp surface circle with a 1 dp line2 border and the filled Play 18 (Pause while [sampling]).
 * The 48 dp touch area overhangs the visual by 2 dp on each side, so the row keeps the board's 44 dp height.
 */
@Composable
private fun PlaySampleButton(sampling: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val c = ZirmetoTheme.colors
    val description = stringResource(if (sampling) R.string.ui_name_stop_sample else R.string.ui_sp_play_sample)
    Box(
        modifier = Modifier
            .overhang(2.dp)
            .touchTarget()
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(44.dp)
                .clip(CircleShape)
                .background(c.sheetField)
                .border(1.dp, c.line2, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            ZirmetoIcon(if (sampling) Glyph.Pause else Glyph.Play, 18.dp, 0f, c.ink, description)
        }
    }
}

/**
 * "Saved voices, closest first" (or "Saved voices" without a voiceprint) and the list card: 1 dp line border,
 * radius 14; rows at least 56 dp, padding 14, gap 10, `body16`; the neutral Likely tag does not highlight its row; 1 dp
 * line dividers; then "Show all" in accentInk when more voices exist.
 */
@Composable
private fun VoicesCard(ui: NameSheetUi, onEvent: (NameSheetEvent) -> Unit, enabled: Boolean = true) {
    val c = ZirmetoTheme.colors
    val shape = ZirmetoTheme.shapes.row
    Column(Modifier.alpha(if (enabled) 1f else DISABLED_ALPHA)) {
        Text(
            text = stringResource(if (ui.ranked) R.string.ui_sp_voices_ranked else R.string.ui_sp_voices),
            modifier = Modifier
                .padding(bottom = 6.dp)
                .semantics { heading() },
            style = ZirmetoTheme.type.fieldLabel,
            color = c.text3,
        )
        Column(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(c.sheetField)
                .border(1.dp, c.sheetLine, shape),
        ) {
            ui.voices.forEachIndexed { i, voice ->
                if (i > 0) RowDivider()
                VoiceRow(
                    text = voice.name,
                    onClick = { onEvent(NameSheetEvent.PickVoice(voice.id)) },
                    likely = voice.likely,
                    tone = voice.tone,
                    enabled = enabled,
                )
            }
            if (ui.showAll) {
                RowDivider()
                VoiceRow(
                    text = stringResource(R.string.ui_name_show_all),
                    onClick = { onEvent(NameSheetEvent.ShowAll) },
                    accent = true,
                    enabled = enabled,
                )
            }
        }
    }
}

@Composable
@Suppress("LongParameterList") // A voice row and the Show all row share it; disabled behind Background voice.
private fun VoiceRow(
    text: String,
    onClick: () -> Unit,
    likely: Boolean = false,
    accent: Boolean = false,
    tone: SpeakerTone? = null,
    enabled: Boolean = true,
) {
    val c = ZirmetoTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (tone != null) Avatar(firstGrapheme(text, LocalFormat.current.locale), tone, size = 32.dp)
        Text(
            text = text,
            modifier = Modifier.weight(1f),
            style = ZirmetoTheme.type.body16,
            color = if (accent) c.accentInk else c.ink,
        )
        if (likely) LikelyTag(stringResource(R.string.ui_sp_likely))
    }
}

/**
 * "Future notes will name Anna automatically. …", or why Remember is disabled. With voice recognition off it is the
 * short "Voice recognition is off. Turn it on in Settings to remember voices.", where Settings is a link that opens
 * Settings (QA 25 Nov, [NameSheetEvent.OpenSettings]).
 */
@Composable
private fun rememberSubtitle(ui: NameSheetUi, onEvent: (NameSheetEvent) -> Unit): AnnotatedString {
    val reason = ui.rememberReason
    if (!ui.rememberEnabled && reason != null) {
        return when (reason) {
            RememberReason.NO_MODEL -> voicesOffLine(onEvent)
            RememberReason.NOT_THIS_RUN -> AnnotatedString(stringResource(R.string.ui_sp_remember_not_this_run))
            RememberReason.NO_PRINT -> AnnotatedString(stringResource(R.string.ui_sp_remember_no_print))
            RememberReason.TOO_LITTLE_SPEECH -> AnnotatedString(stringResource(R.string.ui_sp_remember_too_short))
        }
    }
    val name = ui.name.trim()
    return AnnotatedString(
        if (name.isEmpty()) {
            stringResource(R.string.ui_sp_remember_unnamed)
        } else {
            stringResource(R.string.ui_sp_remember_body, name)
        },
    )
}

@Composable
private fun voicesOffLine(onEvent: (NameSheetEvent) -> Unit): AnnotatedString {
    val c = ZirmetoTheme.colors
    val link = stringResource(R.string.ui_settings_title)
    val line = stringResource(R.string.ui_name_voices_off, LINK_MARK)
    val at = line.indexOf(LINK_MARK)
    return buildAnnotatedString {
        append(line.substring(0, at.coerceAtLeast(0)))
        withLink(
            LinkAnnotation.Clickable(
                tag = "settings",
                styles = TextLinkStyles(SpanStyle(color = c.accentInk, fontWeight = FontWeight.SemiBold)),
            ) { onEvent(NameSheetEvent.OpenSettings) },
        ) { append(link) }
        if (at >= 0) append(line.substring(at + LINK_MARK.length))
    }
}

/** The Name field of a background voice: board 2F's 0.6, a little stronger than the disabled buttons. */
private const val BACKGROUND_FIELD_ALPHA = 0.6f

/** Stands for the Settings link in `ui_name_voices_off` while the line is split around it. */
private const val LINK_MARK = "\u0000"

/**
 * The footer, 4 dp below the gap: "Merge into…" at the start (its text 14 dp in, as on the board), then Cancel and
 * Save 8 dp apart at the end. Save is disabled only for [SaveState.DISABLED].
 */
@Composable
private fun Footer(
    ui: NameSheetUi,
    onEvent: (NameSheetEvent) -> Unit,
    onSave: () -> Unit,
    onBlocked: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // Flow rows: at large font scales Cancel and Save go below "Merge into…", and then below each other, instead
    // of squeezing "Save" into a column of letters.
    FlowRow(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        if (ui.canMerge) {
            val mergeable = !(ui.canBackground && ui.background)
            androidx.compose.material3.TextButton(
                onClick = { onEvent(NameSheetEvent.MergeInto) },
                enabled = mergeable,
                modifier = Modifier
                    .offset(x = (-12).dp)
                    .heightIn(min = 48.dp)
                    .alpha(if (mergeable) 1f else DISABLED_ALPHA),
            ) {
                Text(
                    stringResource(R.string.ui_sp_merge),
                    style = ZirmetoTheme.type.label14,
                    color = ZirmetoTheme.colors.ink,
                )
            }
        } else {
            Spacer(Modifier)
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SecondaryButton(
                text = stringResource(R.string.ui_action_cancel),
                onClick = { onEvent(NameSheetEvent.Cancel) },
                size = SecondaryButtonSize.Regular,
            )
            PrimaryButton(
                text = stringResource(R.string.ui_sp_save),
                onClick = onSave,
                enabled = ui.save != SaveState.DISABLED,
                blockedReason = if (ui.save == SaveState.BLOCKED_BY_QUESTION) {
                    stringResource(R.string.ui_name_answer_first)
                } else {
                    null
                },
                onBlocked = onBlocked,
            )
        }
    }
}
