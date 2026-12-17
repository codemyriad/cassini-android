package io.codemyriad.zirmeto.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * WCAG 2.x contrast of the token pairs in docs/design/ui.md section 11, on the plain JVM. Every pair must reach
 * 4.5 (text) or 3.0 (large text and non-text) in both themes, and the ratio printed in the table must match the
 * tokens to two decimals, so the table and the palette cannot drift apart.
 */
class ContrastTest {
    private class Pair(
        val label: String,
        val min: Double,
        val light: Double?,
        val dark: Double?,
        val fg: (ZirmetoColors) -> Color,
        val bg: (ZirmetoColors) -> Color,
    )

    private val white: (ZirmetoColors) -> Color = { Color.White }

    @Suppress("LongMethod") // One line per row of the table.
    private fun pairs(): List<Pair> = listOf(
        text("ink on bg", 15.34, 15.95, { it.ink }, { it.bg }),
        text("ink on surface", 16.82, 13.97, { it.ink }, { it.surface }),
        text("text2 on bg", 6.24, 9.03, { it.text2 }, { it.bg }),
        text("text2 on surface", 6.84, 7.91, { it.text2 }, { it.surface }),
        text("text2 on boardBg", 5.81, 8.78, { it.text2 }, { it.boardBg }),
        text("text3 on bg", 6.24, 9.03, { it.text3 }, { it.bg }),
        text("text3 on accentTint", 5.70, 6.13, { it.text3 }, { it.accentTint }),
        text("text3 on boardBg", 5.81, 8.78, { it.text3 }, { it.boardBg }),
        text("text4 on sunken", 4.78, 5.88, { it.text4 }, { it.boardBg }),
        text("text4 on bg", 5.13, 6.05, { it.text4 }, { it.bg }),
        text("text4 on surface", 5.63, 5.30, { it.text4 }, { it.surface }),
        text("accentInk on accentTint", 14.03, 10.82, { it.accentInk }, { it.accentTint }),
        text("tealInk on tealTint", 4.73, 6.20, { it.tealInk }, { it.tealTint }),
        text("tealInk on surface", 5.67, 6.93, { it.tealInk }, { it.surface }),
        text("amberInk on amberTint", 6.55, 8.58, { it.amberInk }, { it.amberTint }),
        text("amberInk on amberWash", 6.55, 8.58, { it.amberInk }, { it.amberWash }),
        text("amberInk on surface", 7.60, 9.66, { it.amberInk }, { it.surface }),
        text("redInk on redTint", 5.04, 6.24, { it.redInk }, { it.redTint }),
        text("redInk on surface", 6.11, 6.81, { it.redInk }, { it.surface }),
        text("redInk on bg", 5.57, 7.77, { it.redInk }, { it.bg }),
        text("onAccentFill on accentFill", 15.34, 15.95, { it.onAccentFill }, { it.accentFill }),
        text("accent on surface", 16.82, 13.97, { it.accent }, { it.surface }),
        text("white on red (Record)", 6.11, 6.11, white, { it.red }),
        text("onRed on red (Record)", 6.11, 6.11, { it.onRed }, { it.red }),
        text("onInkFill on inkFill", 15.34, 15.95, { it.onInkFill }, { it.inkFill }),
        text("snackbar action on snackbar", 14.37, 15.95, { it.snackbarAction }, { it.snackbarBg }),
        text("snackbar text on snackbar", 14.37, 15.95, { it.snackbarText }, { it.snackbarBg }),
        text("link on surface", 16.82, 13.97, { it.link }, { it.surface }),
        nonText("progress on line", 9.67, 7.39, { it.progress }, { it.line }),
        nonText("accent on line", 12.43, 10.82, { it.accent }, { it.line }),
        nonText("teal dot on surface", 5.67, 6.93, { it.teal }, { it.surface }),
        nonText("amber dot on surface", 7.60, 9.66, { it.amber }, { it.surface }),
        nonText("error dot on surface", 6.11, 6.81, { it.error }, { it.surface }),
    )

    @Test fun lightPairsMeetTheirMinimumAndTheTable() = check(LightColors) { it.light }

    @Test fun darkPairsMeetTheirMinimumAndTheTable() = check(DarkColors) { it.dark }

    @Test fun recordingPairs() {
        val rec = ZirmetoRecordingColors
        listOf(
            Triple("rec.text", rec.text, 15.95),
            Triple("rec.text2", rec.text2, 9.03),
            Triple("rec.status", rec.status, 7.77),
            Triple("rec.dot", rec.dot, 7.77),
            Triple("rec.barFresh", rec.barFresh, 7.77),
        ).forEach { (label, fg, documented) ->
            val ratio = contrast(fg, rec.bg)
            assertTrue("$label on rec.bg is $ratio", ratio >= TEXT)
            assertEquals("$label on rec.bg", documented, ratio, TABLE_DELTA)
        }
        assertTrue("onPause on pauseFill", contrast(rec.onPause, rec.pauseFill) >= TEXT)
    }

    /** L-24: selected words and search hits keep text AA in both modes. */
    @Test fun highlightAndInkMeetTextContrast() {
        for (colors in listOf(LightColors, DarkColors)) {
            assertTrue(contrast(colors.highlightInk, colors.highlight) >= TEXT)
            assertTrue(contrast(colors.onRecord, colors.errorFill) >= TEXT)
            assertTrue(contrast(colors.onRecord, colors.successFill) >= TEXT)
            assertTrue(contrast(colors.recordInk, colors.recordTint) >= TEXT)
            assertTrue(contrast(colors.neutralInk, colors.neutralTint) >= TEXT)
            for (tone in SpeakerTone.entries) {
                val speaker = colors.speaker(tone)
                assertTrue("$tone on avatar", contrast(speaker.ink, speaker.tint) >= TEXT)
                assertTrue("$tone on ground", contrast(speaker.ink, colors.bg) >= TEXT)
            }
        }
    }

    @Test fun neutralInkOverlayKeepsTextAAOnBothPhoneBackdrops() {
        for (colors in listOf(LightColors, DarkColors)) {
            for (backdrop in listOf(colors.bg, colors.surface, colors.sheetBackground, colors.sheetField)) {
                assertTrue(contrast(colors.ink, backdrop) >= TEXT)
                assertTrue(contrast(colors.text2, backdrop) >= TEXT)
                val fill = colors.ink.copy(alpha = 0.1f).compositeOver(backdrop)
                assertTrue(contrast(colors.ink, fill) >= TEXT)
                assertTrue(contrast(colors.neutralInk, fill) >= TEXT)
            }
            assertTrue(contrast(colors.ink, colors.field) >= TEXT)
            assertTrue(contrast(colors.text2, colors.field) >= TEXT)
            assertTrue(contrast(colors.accentInk, colors.field) >= TEXT)
            assertTrue(contrast(colors.ink, colors.surfaceWash) >= TEXT)
            val likelyFill = colors.ink.copy(alpha = 0.12f).compositeOver(colors.sheetField)
            assertTrue(contrast(colors.ink, likelyFill) >= TEXT)
            val secondaryNoticeFill = colors.ink.copy(alpha = 0.10f).compositeOver(colors.surfaceWash)
            assertTrue(contrast(colors.ink, secondaryNoticeFill) >= TEXT)
        }
    }

    @Test fun librarySearchPlaceholderKeepsTextAA() {
        assertTrue(contrast(LightColors.text2, LightColors.neutralTint) >= TEXT)
        assertTrue(contrast(DarkColors.text2, DarkColors.raised) >= TEXT)
    }

    @Test fun lightScrimUsesTheVendoredAlpha() {
        assertEquals(BrandTokenValues.light.getValue("scrim"), LightColors.scrim)
    }

    private fun check(colors: ZirmetoColors, documented: (Pair) -> Double?) {
        val failures = pairs().mapNotNull { pair ->
            val ratio = contrast(pair.fg(colors), pair.bg(colors))
            val expected = documented(pair)
            when {
                ratio < pair.min -> "${pair.label}: %.2f < %.1f".format(ratio, pair.min)
                expected != null && kotlin.math.abs(ratio - expected) > TABLE_DELTA ->
                    "${pair.label}: %.2f, the table says %.2f".format(ratio, expected)
                else -> null
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    private fun text(label: String, light: Double?, dark: Double?, fg: (ZirmetoColors) -> Color, bg: (ZirmetoColors) -> Color) =
        Pair(label, TEXT, light, dark, fg, bg)

    private fun nonText(label: String, light: Double?, dark: Double?, fg: (ZirmetoColors) -> Color, bg: (ZirmetoColors) -> Color) =
        Pair(label, NON_TEXT, light, dark, fg, bg)

    private companion object {
        const val TEXT = 4.5
        const val NON_TEXT = 3.0
        const val TABLE_DELTA = 0.0051

        /** WCAG 2.x relative luminance of an opaque sRGB colour. */
        fun luminance(c: Color): Double {
            fun channel(v: Float): Double = if (v <= 0.04045f) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
            return 0.2126 * channel(c.red) + 0.7152 * channel(c.green) + 0.0722 * channel(c.blue)
        }

        fun contrast(a: Color, b: Color): Double {
            require(a.alpha == 1f && b.alpha == 1f) { "contrast needs opaque colours" }
            val la = luminance(a)
            val lb = luminance(b)
            return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
        }
    }
}
