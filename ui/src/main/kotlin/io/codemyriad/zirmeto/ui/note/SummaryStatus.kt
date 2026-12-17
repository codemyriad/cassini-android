@file:Suppress("FunctionNaming", "LongParameterList")

package io.codemyriad.zirmeto.ui.note

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import io.codemyriad.zirmeto.ui.R
import io.codemyriad.zirmeto.ui.components.TextButton
import io.codemyriad.zirmeto.ui.components.ZirmetoDialog
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme

enum class SummaryStatus { PREPARING, RUNNING, LIMITED, DISK, MISSING, INTERRUPTED, FAILED }

@Composable
fun SummaryEntry(status: SummaryStatus?, open: () -> Unit, cancel: () -> Unit) {
    FlowRow {
        TextButton(stringResource(R.string.ui_summary_heading), open)
        CancelSummary(status, cancel)
    }
}

@Composable
private fun CancelSummary(status: SummaryStatus?, cancel: () -> Unit) {
    if (status == SummaryStatus.PREPARING || status == SummaryStatus.RUNNING || status == SummaryStatus.INTERRUPTED) {
        TextButton(stringResource(R.string.ui_action_cancel), cancel)
    }
}

@Composable
fun SummaryDialog(
    body: String?,
    status: SummaryStatus?,
    generate: () -> Unit,
    cancel: () -> Unit,
    copy: () -> Unit,
    settings: () -> Unit,
    close: () -> Unit,
    stale: Boolean = false,
) {
    ZirmetoDialog(
        onDismissRequest = close,
        title = stringResource(R.string.ui_summary_heading),
        content = {
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                if (stale) Text(stringResource(R.string.ui_summary_stale))
                SummaryContent(body, status, generate, cancel, copy, settings)
            }
        },
        actions = { TextButton(stringResource(R.string.ui_action_close), close) },
    )
}

private fun SummaryStatus.progressText() = if (this == SummaryStatus.PREPARING) {
    R.string.ui_stage_preparing
} else {
    R.string.ui_summary_generating
}

@Composable
private fun SummaryContent(
    body: String?,
    status: SummaryStatus?,
    generate: () -> Unit,
    cancel: () -> Unit,
    copy: () -> Unit,
    settings: () -> Unit,
) {
    Column {
        when (status) {
            SummaryStatus.PREPARING, SummaryStatus.RUNNING -> {
                Text(stringResource(status.progressText()))
                LinearProgressIndicator(color = ZirmetoTheme.colors.progress, trackColor = ZirmetoTheme.colors.line)
            }
            SummaryStatus.DISK -> Text(stringResource(R.string.ui_summary_disk))
            SummaryStatus.LIMITED -> Text(stringResource(R.string.ui_summary_limited))
            SummaryStatus.MISSING -> Text(stringResource(R.string.ui_summary_missing))
            SummaryStatus.INTERRUPTED -> Text(stringResource(R.string.ui_badge_interrupted))
            SummaryStatus.FAILED -> Text(stringResource(R.string.ui_summary_failed))
            null -> Unit
        }
        FlowRow {
            when (status) {
                SummaryStatus.PREPARING, SummaryStatus.RUNNING -> Unit
                SummaryStatus.MISSING -> TextButton(stringResource(R.string.ui_settings_title), settings)
                else -> {
                    val action = if (body == null) R.string.ui_summary_generate else R.string.ui_summary_regenerate
                    TextButton(stringResource(action), generate)
                }
            }
            CancelSummary(status, cancel)
            if (body != null) TextButton(stringResource(R.string.ui_summary_copy), copy)
        }
        if (body != null) SummaryBody(body)
    }
}

@Composable
private fun SummaryBody(body: String) {
    body.lineSequence().forEach { line ->
        when {
            line.startsWith("## ") -> Text(
                line.removePrefix("## "),
                style = ZirmetoTheme.type.sheetTitle,
                color = ZirmetoTheme.colors.ink,
            )
            line.isNotBlank() && !line.startsWith("# ") -> Text(
                line,
                style = ZirmetoTheme.type.body14,
                color = ZirmetoTheme.colors.text2,
            )
        }
    }
}
