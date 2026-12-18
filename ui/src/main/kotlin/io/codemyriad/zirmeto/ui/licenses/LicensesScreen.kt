// Composables are nouns in PascalCase; the numbers are the values of docs/design/ui.md section 8.
@file:Suppress("FunctionNaming", "MagicNumber")

package io.codemyriad.zirmeto.ui.licenses

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.codemyriad.zirmeto.ui.R
import io.codemyriad.zirmeto.ui.components.GroupCard
import io.codemyriad.zirmeto.ui.components.SettingsRow
import io.codemyriad.zirmeto.ui.components.SettingsTrailing
import io.codemyriad.zirmeto.ui.components.ZirmetoTopBar
import io.codemyriad.zirmeto.ui.components.screenContentWidth
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme

/** The repository the "Source code on GitHub" row opens (features.md section 11). */
const val SOURCE_CODE_URL = "https://github.com/codemyriad/zirmeto-android"

/**
 * Licenses, "Source code and notices" (no board; features.md section 11, ui.md section 8). The list is a
 * [GroupCard] of [SettingsRow]s (title, the licence or a short description, ChevronRight) under the top bar. An
 * opened row ([LicensesUiState.open]) shows its text in a full-screen pane with its own top bar: licence texts in
 * `monoSmall` text3, notices and the privacy text in `body14` as plain paragraphs; both selectable, padding 20.
 * System back in the pane closes it.
 */
@Composable
fun LicensesScreen(
    state: LicensesUiState,
    onEvent: (LicensesEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val open = state.open
    BackHandler(enabled = open != null) { onEvent(LicensesEvent.CloseText) }
    val base = modifier
        .fillMaxSize()
        .background(ZirmetoTheme.colors.bg)
        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
        .screenContentWidth()
    if (open != null) {
        LicenseTextPane(open, onEvent, base)
        return
    }
    Column(
        base
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(bottom = 24.dp),
    ) {
        ZirmetoTopBar(
            title = stringResource(R.string.ui_about_licences),
            onBack = { onEvent(LicensesEvent.Back) },
            backLabel = stringResource(
                if (state.backTo == LicensesBackTo.SETTINGS) R.string.ui_back_to_settings else R.string.ui_back,
            ),
        )
        GroupCard(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp)) {
            state.entries.forEach { entry ->
                SettingsRow(
                    title = entry.title(),
                    subtitle = entry.subtitle(),
                    trailing = SettingsTrailing.Chevron,
                    onClick = { onEvent(LicensesEvent.Open(entry)) },
                )
            }
        }
    }
}

/** The text of an opened row, under a top bar with the row's title; its Back closes the pane. */
@Composable
private fun LicenseTextPane(open: LicenseText, onEvent: (LicensesEvent) -> Unit, modifier: Modifier) {
    val licence = open.entry.isLicenceText()
    val type = ZirmetoTheme.type
    val paragraphs = remember(open.text) { paragraphs(open.text) }
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    Column(modifier) {
        ZirmetoTopBar(
            title = if (open.entry == LicenseEntry.MODEL_SOURCES) {
                stringResource(R.string.ui_guide_details)
            } else {
                open.entry.title()
            },
            onBack = { onEvent(LicensesEvent.CloseText) },
            backLabel = stringResource(R.string.ui_back),
        )
        LazyColumn(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 20.dp, bottom = bottom + 20.dp),
            verticalArrangement = Arrangement.spacedBy(if (licence) 12.dp else 10.dp),
        ) {
            items(paragraphs) { paragraph ->
                SelectionContainer {
                    Text(
                        text = paragraph,
                        style = if (licence) type.monoSmall else type.body14,
                        color = if (licence) ZirmetoTheme.colors.text3 else ZirmetoTheme.colors.ink,
                    )
                }
            }
        }
    }
}

/** The text split at blank lines, each paragraph trimmed. */
private fun paragraphs(text: String): List<String> =
    text.split(Regex("\n\\s*\n")).map(String::trim).filter(String::isNotEmpty)

/** The licence texts (GPLv3) are set in the system text face; the notices and the privacy text in body type. */
private fun LicenseEntry.isLicenceText(): Boolean =
    this == LicenseEntry.ZIRMETO

@Composable
private fun LicenseEntry.title(): String = when (this) {
    LicenseEntry.ZIRMETO -> stringResource(R.string.ui_brand)
    LicenseEntry.THIRD_PARTY -> stringResource(R.string.ui_licenses_third_party)
    LicenseEntry.NATIVE -> stringResource(R.string.ui_licenses_native)
    LicenseEntry.MODELS -> stringResource(R.string.ui_licenses_models)
    LicenseEntry.MODEL_SOURCES -> stringResource(R.string.ui_licenses_sources)
    LicenseEntry.PRIVACY -> stringResource(R.string.ui_licenses_privacy)
    LicenseEntry.SOURCE_CODE -> stringResource(R.string.ui_licenses_source_code)
}

@Composable
private fun LicenseEntry.subtitle(): String = when (this) {
    LicenseEntry.ZIRMETO -> stringResource(R.string.ui_licence_gpl)
    LicenseEntry.THIRD_PARTY -> stringResource(R.string.ui_licenses_third_party_body)
    LicenseEntry.NATIVE -> stringResource(R.string.ui_licenses_native_body)
    LicenseEntry.MODELS -> stringResource(R.string.ui_licenses_models_body)
    LicenseEntry.MODEL_SOURCES -> stringResource(R.string.ui_licenses_sources_body)
    LicenseEntry.PRIVACY -> stringResource(R.string.ui_licenses_privacy_body)
    LicenseEntry.SOURCE_CODE -> SOURCE_CODE_URL.removePrefix("https://")
}
