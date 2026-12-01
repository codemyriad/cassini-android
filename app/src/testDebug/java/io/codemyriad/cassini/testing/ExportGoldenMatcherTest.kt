package io.codemyriad.cassini.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportGoldenMatcherTest {

    @Test fun matchesCanonicalGoldensExactly() {
        assertTrue(ExportGoldenMatcher.matches("fleurs-it-short.txt", SAMPLE_TXT, SAMPLE_TXT))
        assertTrue(ExportGoldenMatcher.matches("fleurs-it-short.srt", SAMPLE_SRT, SAMPLE_SRT))
        assertTrue(ExportGoldenMatcher.matches("fleurs-it-short.vtt", SAMPLE_VTT, SAMPLE_VTT))
    }

    @Test fun matchesDocumentedV63RunnerVariantAcrossAllFormats() {
        val altTxt = SAMPLE_TXT
            .replace("Catena della Sentinella", "catena della Sentinella")
            .replace("massiccio del Winson", "massiccio del Vinson")
        val altSrt = SAMPLE_SRT
            .replace("Catena della Sentinella", "catena della Sentinella")
            .replace("massiccio del Winson", "massiccio del Vinson")
        val altVtt = SAMPLE_VTT
            .replace("Catena della Sentinella", "catena della Sentinella")
            .replace("massiccio del Winson", "massiccio del Vinson")

        assertTrue(ExportGoldenMatcher.matches("fleurs-it-short.txt", SAMPLE_TXT, altTxt))
        assertTrue(ExportGoldenMatcher.matches("fleurs-it-short.srt", SAMPLE_SRT, altSrt))
        assertTrue(ExportGoldenMatcher.matches("fleurs-it-short.vtt", SAMPLE_VTT, altVtt))
    }

    @Test fun rejectsTimestampDriftEvenByOneMillisecond() {
        val shiftedSrt = SAMPLE_SRT.replace("00:00:01,172", "00:00:01,173")
        val shiftedVtt = SAMPLE_VTT.replace("00:00:14.892", "00:00:14.900")

        assertFalse(ExportGoldenMatcher.matches("fleurs-it-short.srt", SAMPLE_SRT, shiftedSrt))
        assertFalse(ExportGoldenMatcher.matches("fleurs-it-short.vtt", SAMPLE_VTT, shiftedVtt))
    }

    @Test fun rejectsUnexpectedTextOrPartialSubstitution() {
        val wrongWord = SAMPLE_TXT.replace("monte Vinson.", "monte Winson.")
        val partialFlip = SAMPLE_TXT.replace("Catena della Sentinella", "catena della Sentinella")
        val missingHeader = SAMPLE_VTT.removePrefix("WEBVTT\n\n")

        assertFalse(ExportGoldenMatcher.matches("fleurs-it-short.txt", SAMPLE_TXT, wrongWord))
        assertFalse(ExportGoldenMatcher.matches("fleurs-it-short.txt", SAMPLE_TXT, partialFlip))
        assertFalse(ExportGoldenMatcher.matches("fleurs-it-short.vtt", SAMPLE_VTT, missingHeader))
    }

    @Test fun rejectsVariantSubstitutionForUnknownGolden() {
        val altTxt = SAMPLE_TXT
            .replace("Catena della Sentinella", "catena della Sentinella")
            .replace("massiccio del Winson", "massiccio del Vinson")

        assertFalse(ExportGoldenMatcher.matches("other-clip.txt", SAMPLE_TXT, altTxt))
    }

    @Test fun normalizeTextReplacesOnlyDatePrefixOnSecondLine() {
        val raw = SAMPLE_TXT.replace("<date>", "1 Dec 2026")
        assertEquals(SAMPLE_TXT, ExportGoldenMatcher.normalizeText(raw))
    }

    private companion object {
        val SAMPLE_TXT = listOf(
            "fleurs-it-short",
            "<date> · 00:15",
            "",
            "[00:01] Speaker 1",
            "La parte settentrionale, conosciuta come Catena della Sentinella, vanta le montagne " +
                "più alte dell'Antartide, il massiccio del Winson, che raggiunge i 4892 metri con il monte Vinson.",
        ).joinToString("\n")

        val SAMPLE_SRT = """
            1
            00:00:01,172 --> 00:00:06,692
            La parte settentrionale, conosciuta come
            Catena della Sentinella, vanta le montagne

            2
            00:00:06,692 --> 00:00:11,332
            più alte dell'Antartide, il
            massiccio del Winson, che raggiunge i

            3
            00:00:11,412 --> 00:00:14,892
            4892 metri con il monte Vinson.
        """.trimIndent()

        val SAMPLE_VTT = """
            WEBVTT

            00:00:01.172 --> 00:00:06.692
            La parte settentrionale, conosciuta come
            Catena della Sentinella, vanta le montagne

            00:00:06.692 --> 00:00:11.332
            più alte dell'Antartide, il
            massiccio del Winson, che raggiunge i

            00:00:11.412 --> 00:00:14.892
            4892 metri con il monte Vinson.
        """.trimIndent()
    }
}
