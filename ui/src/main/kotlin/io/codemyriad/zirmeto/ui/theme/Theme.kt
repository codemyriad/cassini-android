@file:Suppress("MagicNumber") // The fixed on-colours of the Material mapping in docs/design/ui.md section 4.2.

package io.codemyriad.zirmeto.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.Color
import io.codemyriad.zirmeto.ui.format.ProvideSystemFormat

/**
 * The Zirmeto theme: provides [ZirmetoColors] (light or dark), [ZirmetoType], [ZirmetoShapes], [RecordingColors],
 * the system format settings and a [MaterialTheme] mapped from the tokens (docs/design/ui.md section 4.2).
 * The content colour is [ZirmetoColors.ink], so default ripples are ink. There is no dynamic colour.
 */
@Composable
@Suppress("FunctionNaming") // Composables are nouns in PascalCase.
fun ZirmetoTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val colors = if (darkTheme) DarkColors else LightColors
    CompositionLocalProvider(
        LocalZirmetoColors provides colors,
        LocalZirmetoType provides ZirmetoTypography,
        LocalZirmetoShapes provides ZirmetoShapeSet,
        LocalRecordingColors provides ZirmetoRecordingColors,
    ) {
        MaterialTheme(
            colorScheme = colors.toColorScheme(),
            typography = ZirmetoTypography.toMaterialTypography(),
            shapes = ZirmetoShapeSet.toMaterialShapes(),
        ) {
            // Ripples and Texts without a colour follow the content colour, which M3 leaves at black.
            CompositionLocalProvider(LocalContentColor provides colors.ink) {
                ProvideSystemFormat(content)
            }
        }
    }
}

/** Reads the tokens of the enclosing [ZirmetoTheme]. Screens use only these, never raw values. */
object ZirmetoTheme {
    val colors: ZirmetoColors
        @Composable @ReadOnlyComposable
        get() = LocalZirmetoColors.current

    val type: ZirmetoType
        @Composable @ReadOnlyComposable
        get() = LocalZirmetoType.current

    val shapes: ZirmetoShapes
        @Composable @ReadOnlyComposable
        get() = LocalZirmetoShapes.current

    val recording: RecordingColors
        @Composable @ReadOnlyComposable
        get() = LocalRecordingColors.current

    val spacing: ZirmetoSpacing
        get() = ZirmetoSpacing
}

/**
 * The Material roles of docs/design/ui.md section 4.2, the same mapping for both sets. In light, the on-colours of
 * teal, amber and redInk are white as written there. In dark those fills are light colours, so their on-colour is
 * [ZirmetoColors.bg]: white on them would fail contrast. The inverse roles follow the snackbar tokens, which give
 * the values of ui.md (#9DB4FF, #14171A on #F2F3F5 in light; #ECEEF1 and #14171A in dark).
 */
internal fun ZirmetoColors.toColorScheme(): ColorScheme {
    val onStrong = if (isDark) bg else onAccentFill
    val base = if (isDark) darkColorScheme() else lightColorScheme()
    return base.copy(
        primary = accentFill,
        onPrimary = onAccentFill,
        primaryContainer = accentTint,
        onPrimaryContainer = accentInk,
        inversePrimary = snackbarAction,
        secondary = teal,
        onSecondary = onStrong,
        secondaryContainer = tealTint,
        onSecondaryContainer = tealInk,
        tertiary = amber,
        onTertiary = onStrong,
        tertiaryContainer = amberTint,
        onTertiaryContainer = amberInk,
        error = redInk,
        onError = onStrong,
        errorContainer = redTint,
        onErrorContainer = redInk,
        background = bg,
        onBackground = ink,
        surface = surface,
        onSurface = ink,
        surfaceVariant = bg,
        onSurfaceVariant = text2,
        surfaceTint = Color.Transparent,
        surfaceBright = surface,
        surfaceDim = boardBg,
        surfaceContainerLowest = surface,
        surfaceContainerLow = surface,
        surfaceContainer = surface,
        surfaceContainerHigh = surface,
        surfaceContainerHighest = surface,
        inverseSurface = snackbarBg,
        inverseOnSurface = snackbarText,
        outline = line2,
        outlineVariant = line,
        scrim = scrim.copy(alpha = 1f),
    )
}
