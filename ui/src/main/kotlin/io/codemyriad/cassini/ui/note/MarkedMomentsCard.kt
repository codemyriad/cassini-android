// Composables are nouns in PascalCase; dimensions follow the Cassini Android design system.
@file:Suppress("FunctionNaming", "MagicNumber")

package io.codemyriad.cassini.ui.note

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.codemyriad.cassini.ui.R
import io.codemyriad.cassini.ui.components.IconButton44
import io.codemyriad.cassini.ui.format.Counts
import io.codemyriad.cassini.ui.format.Durations
import io.codemyriad.cassini.ui.theme.CassiniTheme
import io.codemyriad.cassini.ui.theme.CassiniIcon
import io.codemyriad.cassini.ui.theme.Glyph
import kotlinx.collections.immutable.ImmutableList

/**
 * Collapsible "N marked moments" card above the transcript (cassini-ux D116, D-1289, D-1290).
 *
 * Hidden when [moments] is empty. Each row shows a monospaced timestamp, a 1-line speaker/words preview (or user
 * label when set), taps to seek to `atMs`, and offers a remove action keying by `id`.
 */
@Composable
internal fun MarkedMomentsCard(
    moments: ImmutableList<MarkedMomentUi>,
    onEvent: (NoteEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (moments.isEmpty()) return
    val c = CassiniTheme.colors
    val t = CassiniTheme.type
    var expanded by rememberSaveable { mutableStateOf(true) }
    val toggleLabel = stringResource(R.string.ui_moments_card_toggle_a11y)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, bottom = 12.dp)
            .testTag("marked-moments-card")
            .clip(CassiniTheme.shapes.row)
            .background(c.surface)
            .border(1.dp, c.line, CassiniTheme.shapes.row),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .testTag("marked-moments-toggle")
                .clickable(role = Role.Button, onClickLabel = toggleLabel) { expanded = !expanded }
                .semantics(mergeDescendants = true) { contentDescription = toggleLabel }
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CassiniIcon(Glyph.Bookmark, 16.dp, 1.8f, c.text2, contentDescription = null)
            Text(
                text = Counts.plural(R.plurals.ui_moments_card_heading, moments.size),
                style = t.body14.copy(fontWeight = FontWeight.W600),
                color = c.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.weight(1f))
            CassiniIcon(
                glyph = if (expanded) Glyph.ChevronUp else Glyph.ChevronDown,
                size = 18.dp,
                stroke = 1.8f,
                tint = c.text2,
                contentDescription = null,
            )
        }
        if (expanded) {
            moments.forEach { moment ->
                HorizontalDivider(color = c.line)
                MarkedMomentRow(moment = moment, onEvent = onEvent)
            }
        }
    }
}

@Composable
private fun MarkedMomentRow(moment: MarkedMomentUi, onEvent: (NoteEvent) -> Unit) {
    val c = CassiniTheme.colors
    val t = CassiniTheme.type
    val clock = Durations.clock(moment.atMs)
    val seekDescription = stringResource(R.string.ui_moments_seek_a11y, clock)
    val preview = when {
        !moment.label.isNullOrBlank() -> moment.label
        !moment.speakerLabel.isNullOrBlank() && !moment.previewText.isNullOrBlank() ->
            "${moment.speakerLabel}: ${moment.previewText}"
        !moment.previewText.isNullOrBlank() -> moment.previewText
        else -> null
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .testTag("marked-moment-${moment.id}")
            .padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 48.dp)
                .clickable(role = Role.Button, onClickLabel = seekDescription) {
                    onEvent(NoteEvent.SeekToMoment(moment.atMs))
                }
                .semantics(mergeDescendants = true) { contentDescription = seekDescription }
                .padding(vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = clock,
                style = t.monoTime,
                color = c.accent,
                maxLines = 1,
                softWrap = false,
            )
            if (preview != null) {
                Text(
                    text = preview,
                    style = t.body14,
                    color = c.text2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        IconButton44(
            glyph = Glyph.Close,
            contentDescription = stringResource(R.string.ui_moments_remove),
            onClick = { onEvent(NoteEvent.RemoveMoment(moment.id)) },
            modifier = Modifier.testTag("marked-moment-remove-${moment.id}"),
            iconSize = 16.dp,
            stroke = 1.8f,
            tint = c.text2,
        )
    }
}
