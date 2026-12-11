@file:Suppress("FunctionNaming")

package io.codemyriad.cassini.ui.settings

import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import io.codemyriad.cassini.ui.R
import io.codemyriad.cassini.ui.components.ConfirmDialog
import io.codemyriad.cassini.ui.components.HelperText
import io.codemyriad.cassini.ui.components.SettingsRow
import io.codemyriad.cassini.ui.components.SettingsTrailing
import io.codemyriad.cassini.ui.format.Sizes
import io.codemyriad.cassini.ui.theme.Tone

@Composable
internal fun SemanticModelRow(model: SemanticModelUi, onEvent: (SettingsEvent) -> Unit) {
    val name = stringResource(R.string.ui_semantic_name)
    val ready = model.status == ModelStatusUi.Ready
    val action = when {
        model.cancellable -> SettingsEvent.CancelSemantic
        model.status.canOpenDownload -> SettingsEvent.DownloadSemantic
        else -> null
    }
    var confirming by rememberSaveable(ready) { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        SettingsRow(
            name,
            modifier = Modifier.weight(1f),
            subtitle = Sizes.megabytes(model.bytes),
            trailing = SettingsTrailing.Status(
                when (action) {
                    SettingsEvent.CancelSemantic -> stringResource(R.string.ui_action_cancel)
                    SettingsEvent.DownloadSemantic -> stringResource(R.string.ui_action_download)
                    else -> modelStatusLabel(model.status)
                },
                Tone.Plain,
            ),
            onClick = action?.let { { onEvent(it) } },
        )
        if (ready) ModelOptions(name, { confirming = true })
    }
    HelperText(stringResource(R.string.ui_semantic_description))
    if (model.cancellable) HelperText(modelStatusLabel(model.status))
    model.error?.let { HelperText(stringResource(it)) }
    if (confirming && ready) {
        ConfirmDialog(
            spec = removeModelSpec(name, model.bytes),
            onConfirm = {
                confirming = false
                onEvent(SettingsEvent.RemoveSemantic)
            },
            onDismiss = { confirming = false },
        )
    }
}
