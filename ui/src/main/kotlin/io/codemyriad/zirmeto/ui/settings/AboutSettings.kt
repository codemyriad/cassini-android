@file:Suppress("FunctionNaming", "MagicNumber")

package io.codemyriad.zirmeto.ui.settings

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.codemyriad.zirmeto.ui.R
import io.codemyriad.zirmeto.ui.components.HelperText
import io.codemyriad.zirmeto.ui.format.Counts
import io.codemyriad.zirmeto.ui.licenses.SOURCE_CODE_URL
import io.codemyriad.zirmeto.ui.theme.Glyph
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme
import kotlinx.coroutines.delay

@Composable
internal fun AboutSettings(state: SettingsUiState, onEvent: (SettingsEvent) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Image(
            painterResource(R.drawable.ui_ic_stat_logo),
            contentDescription = null,
            modifier = Modifier.size(80.dp, 56.dp).testTag("about-mark"),
            colorFilter = ColorFilter.tint(ZirmetoTheme.colors.ink),
        )
        Text(stringResource(R.string.ui_brand), Modifier.padding(top = 16.dp), style = ZirmetoTheme.type.sheetTitle)
        VersionLine(state, onEvent)
        Text(
            stringResource(R.string.ui_about_tagline),
            Modifier.padding(top = 12.dp),
            style = ZirmetoTheme.type.body16,
            textAlign = TextAlign.Center,
            color = ZirmetoTheme.colors.text2,
        )
    }
    SettingsGroup {
        AboutLink(R.string.ui_about_help, stringResource(R.string.ui_about_help_subtitle)) {
            onEvent(SettingsEvent.OpenHelp)
        }
        AboutLink(R.string.ui_about_report_problem, stringResource(R.string.ui_about_report_problem_subtitle)) {
            onEvent(SettingsEvent.OpenReportProblem)
        }
        AboutLink(R.string.ui_about_privacy, stringResource(R.string.ui_about_privacy_subtitle)) {
            onEvent(SettingsEvent.OpenPrivacy)
        }
        AboutLink(R.string.ui_about_licences, stringResource(R.string.ui_about_licences_subtitle)) {
            onEvent(SettingsEvent.OpenLicenses)
        }
        AboutLink(R.string.ui_about_source, SOURCE_CODE_URL.removePrefix("https://")) {
            onEvent(SettingsEvent.OpenSourceCode)
        }
    }
    HelperText(stringResource(R.string.ui_about_licence_line, state.copyrightYear))
}

/**
 * "Version 0.4.2": eight taps in a row unlock Experimental features (D-1178, [ExperimentalTaps]). The streak ends
 * after [ExperimentalTaps.TAP_RESET_MS] without a tap or when About is left (the state is not saved).
 */
@Composable
private fun VersionLine(state: SettingsUiState, onEvent: (SettingsEvent) -> Unit) {
    var streak by remember { mutableIntStateOf(0) }
    var taps by remember { mutableIntStateOf(0) }
    var feedback by remember { mutableStateOf<ExperimentalTaps.Feedback>(ExperimentalTaps.Feedback.None) }
    LaunchedEffect(taps) {
        if (taps == 0) return@LaunchedEffect
        delay(ExperimentalTaps.TAP_RESET_MS)
        streak = 0
        feedback = ExperimentalTaps.Feedback.None
    }
    Text(
        stringResource(R.string.ui_about_version, state.version),
        Modifier.clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            onClickLabel = null,
        ) {
            val (next, shown) = ExperimentalTaps.tap(streak, state.experimentalUnlocked)
            streak = next
            feedback = shown
            taps++
            if (shown == ExperimentalTaps.Feedback.Unlocked) onEvent(SettingsEvent.UnlockExperimental)
        },
        style = ZirmetoTheme.type.body14,
        color = ZirmetoTheme.colors.text2,
    )
    val message = when (val shown = feedback) {
        ExperimentalTaps.Feedback.None -> null
        is ExperimentalTaps.Feedback.TapsAway -> Counts.plural(R.plurals.ui_experimental_taps_away, shown.taps)
        ExperimentalTaps.Feedback.Unlocked -> stringResource(R.string.ui_experimental_unlocked)
        ExperimentalTaps.Feedback.AlreadyUnlocked -> stringResource(R.string.ui_experimental_already_unlocked)
    }
    if (message != null) {
        Text(
            message,
            Modifier.padding(top = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
            style = ZirmetoTheme.type.caption,
            color = ZirmetoTheme.colors.accentInk,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun AboutLink(title: Int, subtitle: String, onClick: () -> Unit) {
    val glyph = when (title) {
        R.string.ui_about_privacy -> Glyph.Shield
        R.string.ui_about_licences -> Glyph.TextFile
        R.string.ui_about_source -> Glyph.Share
        else -> Glyph.Info
    }
    MapRow(stringResource(title), "", glyph, subtitle, onClick)
}
