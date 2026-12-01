package io.codemyriad.cassini.testing

/**
 * Compares real-model transcript exports against committed goldens.
 *
 * With Silero VAD v6.3 (8 ms earlier speech boundaries), Parakeet INT8 decoding on `fleurs-it-short` is stable in
 * cue timestamps and structure across x86_64 CI runners, but can emit either of two exact wording variants depending
 * on CPU microarchitecture / float reduction order:
 * - Canonical golden (`46652151910`, `46655649431`): `Catena della Sentinella` + `massiccio del Winson`
 * - Alternate runner variant (`46649557830`, `46657783792`): `catena della Sentinella` + `massiccio del Vinson`
 *
 * Only these two exact variants are accepted for `fleurs-it-short.{txt,srt,vtt}`; any timestamp, line-wrap, header,
 * or other text difference still fails.
 */
object ExportGoldenMatcher {
    private val FLEURS_IT_SHORT_GOLDENS = setOf(
        "fleurs-it-short.txt",
        "fleurs-it-short.srt",
        "fleurs-it-short.vtt",
    )

    private val FLEURS_IT_SHORT_ALT_SUBSTITUTIONS = listOf(
        "Catena della Sentinella" to "catena della Sentinella",
        "massiccio del Winson" to "massiccio del Vinson",
    )

    /** True when [actual] equals [expected] or a documented exact runner variant for [goldenName]. */
    fun matches(goldenName: String, expected: String, actual: String): Boolean =
        actual == expected ||
            (goldenName in FLEURS_IT_SHORT_GOLDENS && applyExactVariant(expected, FLEURS_IT_SHORT_ALT_SUBSTITUTIONS) == actual)

    /** The TXT export with its date (line 2, before " · ") replaced by `<date>`. */
    fun normalizeText(text: String): String {
        val lines = text.split('\n').toMutableList()
        if (lines.size > 1) lines[1] = "<date> · " + lines[1].substringAfterLast(" · ")
        return lines.joinToString("\n")
    }

    private fun applyExactVariant(expected: String, substitutions: List<Pair<String, String>>): String? {
        var candidate = expected
        for ((from, to) in substitutions) {
            if (from !in candidate) return null
            candidate = candidate.replace(from, to)
        }
        return candidate
    }
}
