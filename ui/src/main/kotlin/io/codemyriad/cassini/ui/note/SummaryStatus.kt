@file:Suppress("FunctionNaming", "LongParameterList")

package io.codemyriad.cassini.ui.note

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import io.codemyriad.cassini.ui.R
import io.codemyriad.cassini.ui.components.TextButton

enum class SummaryStatus { RUNNING, LIMITED, MISSING, FAILED }

@Composable
fun SummaryEntry(status: SummaryStatus?, open: () -> Unit, cancel: () -> Unit) {
    FlowRow {
        TextButton(stringResource(R.string.summary_heading), open)
        if (status == SummaryStatus.RUNNING) {
            TextButton(stringResource(R.string.ui_action_cancel), cancel)
        }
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
) {
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.summary_heading)) },
        text = { SummaryContent(body, status, generate, cancel, copy, settings) },
        confirmButton = { TextButton(stringResource(R.string.ui_action_close), close) },
    )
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
    Column(Modifier.verticalScroll(rememberScrollState())) {
        when (status) {
            SummaryStatus.RUNNING -> LinearProgressIndicator()
            SummaryStatus.LIMITED -> Text(stringResource(R.string.summary_limited))
            SummaryStatus.MISSING -> Text(stringResource(R.string.summary_missing))
            SummaryStatus.FAILED -> Text(stringResource(R.string.summary_failed))
            null -> Unit
        }
        FlowRow {
            when (status) {
                SummaryStatus.RUNNING -> TextButton(stringResource(R.string.ui_action_cancel), cancel)
                SummaryStatus.MISSING -> TextButton(stringResource(R.string.ui_settings_title), settings)
                else -> {
                    val action = if (body == null) R.string.summary_generate else R.string.summary_regenerate
                    TextButton(stringResource(action), generate)
                }
            }
            if (body != null) TextButton(stringResource(R.string.summary_copy), copy)
        }
        if (body != null) SummaryBody(body)
    }
}

@Composable
private fun SummaryBody(body: String) {
    body.lineSequence().forEach { line ->
        when {
            line.startsWith("## ") -> Text(line.removePrefix("## "), style = MaterialTheme.typography.titleMedium)
            line.isNotBlank() && !line.startsWith("# ") -> Text(line)
        }
    }
}
