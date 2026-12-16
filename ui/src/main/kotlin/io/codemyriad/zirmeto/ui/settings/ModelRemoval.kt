// Composables are nouns in PascalCase.
@file:Suppress("FunctionNaming")

package io.codemyriad.zirmeto.ui.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.codemyriad.zirmeto.ui.R
import io.codemyriad.zirmeto.ui.components.ZirmetoMenu
import io.codemyriad.zirmeto.ui.components.ZirmetoMenuItem
import io.codemyriad.zirmeto.ui.components.ConfirmDialog
import io.codemyriad.zirmeto.ui.components.ConfirmSpec
import io.codemyriad.zirmeto.ui.components.IconButton44
import io.codemyriad.zirmeto.ui.format.ModelPartUi
import io.codemyriad.zirmeto.ui.format.Sizes
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme
import io.codemyriad.zirmeto.ui.theme.Glyph

/** The model's name as its row shows it: "Parakeet Ultra" for speech, the part's row name for the speaker models. */
@Composable
internal fun modelName(part: ModelPartUi): String =
    if (part == ModelPartUi.SPEECH) stringResource(R.string.ui_model_parakeet) else part.label()

/**
 * D117 step 1: the low-prominence trigger of a downloaded model row (PARITY "Downloaded model removal contract"). A
 * secondary row action, never a filled or red button: the row's "Options for {model}" overflow (text2 tint) opens a
 * menu whose only item is "Remove…" in ink. It never deletes: it sends [SettingsEvent.RemoveModel], which opens
 * HARMONY §7 confirmation 6.
 */
@Composable
internal fun ModelOptions(part: ModelPartUi, onEvent: (SettingsEvent) -> Unit, modifier: Modifier = Modifier) {
    ModelOptions(modelName(part), { onEvent(SettingsEvent.RemoveModel(part)) }, modifier)
}

@Composable
internal fun ModelOptions(name: String, onRemove: () -> Unit, modifier: Modifier = Modifier) {
    var open by rememberSaveable { mutableStateOf(false) }
    Box(modifier) {
        IconButton44(
            glyph = Glyph.MoreSmall,
            contentDescription = stringResource(R.string.ui_voices_options, name),
            onClick = { open = true },
            iconSize = 20.dp,
            stroke = 0f,
            tint = ZirmetoTheme.colors.text2,
        )
        ZirmetoMenu(expanded = open, onDismissRequest = { open = false }) {
            ZirmetoMenuItem(
                text = stringResource(R.string.ui_models_remove),
                onClick = {
                    open = false
                    onRemove()
                },
            )
        }
    }
}

/**
 * D117 step 2, HARMONY §7 confirmation 6: "Remove {model}?" / "Its files ({size}) are deleted. You can download it
 * again later." / Cancel / Remove (destructive). Cancel, Back and a tap outside keep every file; there is no default
 * button, so a hardware Return never deletes. Only Remove sends [SettingsEvent.ConfirmRemoveModel].
 */
@Composable
internal fun RemoveModelDialog(row: ModelRowUi, onEvent: (SettingsEvent) -> Unit) {
    ConfirmDialog(
        spec = removeModelSpec(row),
        onConfirm = { onEvent(SettingsEvent.ConfirmRemoveModel) },
        onDismiss = { onEvent(SettingsEvent.DismissRemoveModel) },
    )
}

/** The copy of confirmation 6 for [row]; `{size}` is the row's manifest size (HARMONY §12). */
@Composable
fun removeModelSpec(row: ModelRowUi): ConfirmSpec = removeModelSpec(modelName(row.part), row.bytes)

@Composable
internal fun removeModelSpec(name: String, bytes: Long): ConfirmSpec = removeModelSpec(name, Sizes.megabytes(bytes))

@Composable
private fun removeModelSpec(name: String, size: String): ConfirmSpec = ConfirmSpec(
    title = stringResource(R.string.ui_models_remove_title, name),
    body = stringResource(R.string.ui_models_remove_body, size),
    confirm = stringResource(R.string.ui_models_remove_primary),
    destructive = true,
)

/** Same two-step removal for locally imported and downloaded summary or title weights. [size] is the row's own text. */
@Composable
fun SummaryModelOptions(name: String, size: String, remove: () -> Unit) {
    var confirming by rememberSaveable { mutableStateOf(false) }
    ModelOptions(name, { confirming = true })
    if (confirming) {
        ConfirmDialog(
            spec = removeModelSpec(name, size),
            onConfirm = {
                confirming = false
                remove()
            },
            onDismiss = { confirming = false },
        )
    }
}
