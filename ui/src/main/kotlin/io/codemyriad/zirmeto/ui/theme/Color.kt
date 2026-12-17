// Authored Android role aliases. Values live only in generated BrandTokenValues.kt.
@file:Suppress("MagicNumber", "MatchingDeclarationName")

package io.codemyriad.zirmeto.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * The colour tokens of docs/design/ui.md section 4.1. Screens and components read them through
 * `ZirmetoTheme.colors` and never use a raw hex value. [LightColors] and [DarkColors] are the two sets.
 */
@Immutable
@Suppress("LongParameterList") // One parameter per token of the table.
class ZirmetoColors(
    /** True for the dark set. Board frames and window-level code use it to pick the matching resources. */
    val isDark: Boolean,
    /** Primary text. */
    val ink: Color,
    /** Screen background; also the window background `ui_window_bg`. */
    val bg: Color,
    /** Cards, the transcript pane and the player. */
    val surface: Color,
    /** Highlighted sheet rows ("Zirmeto document", "Likely"). */
    val surfaceWash: Color,
    /** The States board background and the inactive slider track. */
    val boardBg: Color,
    /** Meta text, captions, icons and section headers. */
    val text2: Color,
    /** Card bodies, placeholder-speaker paragraphs, the settled draft and the States column headings. */
    val text3: Color,
    /** Unsettled draft words and placeholders, using the canonical ink-3 role. */
    val text4: Color,
    /** Hairlines and card borders. */
    val line: Color,
    /** Outline buttons and chips, the drag handle. */
    val line2: Color,
    /** The dashed "Words may still change" tag and the plain-banner dot. */
    val line3: Color,
    /** Slider, cursor, dots, checkbox. */
    val accent: Color,
    /** Primary buttons and switch tracks. */
    val accentFill: Color,
    /** Text and icons on [accentFill]. */
    val onAccentFill: Color,
    /** Text on [accentTint], text buttons. */
    val accentInk: Color,
    /** Neutral control tint. */
    val accentTint: Color,
    /** Linear progress fills only. */
    val progress: Color,
    /** Success status. */
    val teal: Color,
    val tealInk: Color,
    val tealTint: Color,
    /** Warn tone. */
    val amber: Color,
    val amberInk: Color,
    val amberTint: Color,
    val amberWash: Color,
    /** Unnamed-speaker question fill; its border uses the unnamed speaker ink. */
    val speakerQuestionWash: Color,
    /** Record, error and destructive actions. */
    val red: Color,
    val redInk: Color,
    val redTint: Color,
    val redLine: Color,
    /** Text and icons on [red] (the Record button). */
    val onRed: Color,
    /** Ink pills, play/pause and the selected segment. */
    val inkFill: Color,
    val onInkFill: Color,
    val snackbarBg: Color,
    val snackbarText: Color,
    val snackbarAction: Color,
    /** Behind sheets and dialogs, with the canonical alpha. */
    val scrim: Color,
    /** Inline links (underlined). */
    val link: Color,
    /** Canonical decided/placeholder roles; null until the W1 look preview activates them. */
    internal val brand: Map<String, Color>? = null,
    // Alex’s decided roles; speakers never read accent or status families.
    val errorFill: Color = canvasValue(isDark, "error-fill"),
    val successFill: Color = canvasValue(isDark, "success-fill"),
    val speaker0: Color = canvasValue(isDark, "speaker-0"),
    val speaker1: Color = canvasValue(isDark, "speaker-1"),
    val speaker2: Color = canvasValue(isDark, "speaker-2"),
    val speaker3: Color = canvasValue(isDark, "speaker-3"),
    val speaker4: Color = canvasValue(isDark, "speaker-4"),
    val speaker5: Color = canvasValue(isDark, "speaker-5"),
    val speaker6: Color = canvasValue(isDark, "speaker-6"),
    val avatar0: Color = canvasValue(isDark, "avatar-0"),
    val avatar1: Color = canvasValue(isDark, "avatar-1"),
    val avatar2: Color = canvasValue(isDark, "avatar-2"),
    val avatar3: Color = canvasValue(isDark, "avatar-3"),
    val avatar4: Color = canvasValue(isDark, "avatar-4"),
    val avatar5: Color = canvasValue(isDark, "avatar-5"),
    val avatar6: Color = canvasValue(isDark, "avatar-6"),
) {
    val focusRing: Color get() = ink.copy(alpha = 0.40f)
    val overlayEdge: Color get() = ink.copy(alpha = 0.14f)
    val librarySearchBackground: Color get() = if (isDark) raised else neutralTint
    val sheetLine: Color get() = if (isDark) line else lineSoft
    val sheetBackground: Color get() = if (isDark) BrandTokenValues.darkSheet else raised
    val sheetField: Color get() = if (isDark) raised else this.field
    val sheetWash: Color get() = if (isDark) raised else surfaceWash
    val meetingSurface: Color get() = if (isDark) bg else surface
    val highlight: Color get() = brand?.getValue("highlight") ?: accentTint
    val highlightInk: Color get() = brand?.getValue("highlight-ink") ?: ink
    val record: Color get() = brand?.getValue("record") ?: red
    val recordInk: Color get() = brand?.getValue("record-ink") ?: redInk
    val recordTint: Color get() = brand?.getValue("record-tint") ?: redTint
    val field: Color get() = brand?.getValue("field") ?: surface
    val lineSoft: Color get() = brand?.getValue("line-soft") ?: line
    val onRecord: Color get() = brand?.getValue("on-record") ?: onRed
    val error: Color get() = brand?.getValue("error") ?: redInk
    val neutralInk: Color get() = brand?.getValue("neutral-ink") ?: ink
    val neutralTint: Color get() = brand?.getValue("neutral-tint") ?: surface
    val raised: Color get() = brand?.getValue("raised") ?: surface
}

// W1 preview activates Alex’s decided palette; values come only from the pinned source.

// Source: codemyriad/cassini-ux@ccae1d24579680fada07497f77f8017c1a8d01f0, brand/tokens.json.
// Android-only secondary roles alias published tokens; speaker/avatar pairs have their own roles.
internal val CanvasRoleTokens = mapOf(
    "speakerQuestionWash" to "avatar-0",
    "errorFill" to "error-fill",
    "successFill" to "success-fill",
    "speaker0" to "speaker-0",
    "speaker1" to "speaker-1",
    "speaker2" to "speaker-2",
    "speaker3" to "speaker-3",
    "speaker4" to "speaker-4",
    "speaker5" to "speaker-5",
    "speaker6" to "speaker-6",
    "avatar0" to "avatar-0",
    "avatar1" to "avatar-1",
    "avatar2" to "avatar-2",
    "avatar3" to "avatar-3",
    "avatar4" to "avatar-4",
    "avatar5" to "avatar-5",
    "avatar6" to "avatar-6",
    "ink" to "ink",
    "bg" to "ground",
    "surface" to "surface",
    "surfaceWash" to "sunken",
    "boardBg" to "sunken",
    "text2" to "ink-2",
    "text3" to "ink-2",
    "text4" to "ink-3",
    "line" to "line",
    "line2" to "line",
    "line3" to "ink-3",
    "accent" to "accent",
    "accentFill" to "accent-strong",
    "onAccentFill" to "on-accent",
    "accentInk" to "accent-ink",
    "accentTint" to "accent-tint",
    "progress" to "progress",
    "teal" to "success",
    "tealInk" to "success",
    "tealTint" to "success-tint",
    "amber" to "warn-ink",
    "amberInk" to "warn-ink",
    "amberTint" to "warn-tint",
    "amberWash" to "warn-tint",
    "red" to "record",
    "redInk" to "error",
    "redTint" to "error-tint",
    "redLine" to "error",
    "onRed" to "on-record",
    "inkFill" to "ink",
    "onInkFill" to "ground",
    "snackbarBg" to "inverse",
    "snackbarText" to "on-inverse",
    "snackbarAction" to "inverse-accent",
    "scrim" to "scrim",
    "link" to "accent",
)

internal fun canvasColors(dark: Boolean): ZirmetoColors {
    val values = if (dark) BrandTokenValues.dark else BrandTokenValues.light
    fun role(name: String): Color = values.getValue(CanvasRoleTokens.getValue(name))
    return ZirmetoColors(
        isDark = dark,
        ink = role("ink"),
        bg = role("bg"),
        surface = role("surface"),
        surfaceWash = role("surfaceWash"),
        boardBg = role("boardBg"),
        text2 = role("text2"),
        text3 = role("text3"),
        text4 = role("text4"),
        line = role("line"),
        line2 = role("line2"),
        line3 = role("line3"),
        accent = role("accent"),
        accentFill = role("accentFill"),
        onAccentFill = role("onAccentFill"),
        accentInk = role("accentInk"),
        accentTint = role("accentTint"),
        progress = role("progress"),
        teal = role("teal"),
        tealInk = role("tealInk"),
        tealTint = role("tealTint"),
        amber = role("amber"),
        amberInk = role("amberInk"),
        amberTint = role("amberTint"),
        amberWash = role("amberWash"),
        red = role("red"),
        redInk = role("redInk"),
        redTint = role("redTint"),
        redLine = role("redLine"),
        onRed = role("onRed"),
        inkFill = role("inkFill"),
        onInkFill = role("onInkFill"),
        snackbarBg = role("snackbarBg"),
        snackbarText = role("snackbarText"),
        snackbarAction = role("snackbarAction"),
        scrim = role("scrim"),
        link = role("link"),
        speakerQuestionWash = role("speakerQuestionWash"),
        brand = values,
    )
}

/** Provided by `ZirmetoTheme`; the default is the light set so a bare preview still renders. */
val LightColors: ZirmetoColors = canvasColors(dark = false)
val DarkColors: ZirmetoColors = canvasColors(dark = true)

val LocalZirmetoColors = staticCompositionLocalOf { LightColors }
