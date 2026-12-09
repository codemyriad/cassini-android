package io.codemyriad.cassini.core.format

/**
 * Write-time D47 / D38.5 quote normalization (cassini-ux `contract/TRANSCRIPTION-PARITY.md` section 4.3, Stage 6;
 * `reference.py:normalize_d47_quotes`). Runs on the final words after language labeling, so the label sees the
 * recognizer's own text.
 *
 * Within each consecutive run of one speaker, straight double quotes (`U+0022`) pair in reading order: odd occurrences
 * become `U+201C`, even ones `U+201D`. Pairing never crosses a speaker change. A run's final unpaired quote is removed,
 * and a word left empty by that is dropped. Curly quotes and apostrophes stay verbatim.
 */
object QuotePairing {
    private const val STRAIGHT = '"'
    private const val OPENING = '“'
    private const val CLOSING = '”'

    fun apply(words: List<Word>): List<Word> {
        if (words.none { STRAIGHT in it.text }) return words
        val out = ArrayList<Word>(words.size)
        var runStart = 0
        while (runStart < words.size) {
            val speaker = words[runStart].speaker
            var runEnd = runStart + 1
            while (runEnd < words.size && words[runEnd].speaker == speaker) runEnd++
            val total = (runStart until runEnd).sumOf { index -> words[index].text.count { it == STRAIGHT } }
            val paired = total - total % 2
            var seen = 0
            for (index in runStart until runEnd) {
                val word = words[index]
                if (STRAIGHT !in word.text) {
                    out += word
                    continue
                }
                val text = buildString(word.text.length) {
                    for (ch in word.text) {
                        if (ch != STRAIGHT) {
                            append(ch)
                        } else if (++seen <= paired) {
                            append(if (seen % 2 == 1) OPENING else CLOSING)
                        }
                    }
                }.trim()
                if (text.isNotEmpty()) out += word.copy(text = text)
            }
            runStart = runEnd
        }
        return out
    }

    fun apply(transcript: Transcript): Transcript {
        val words = apply(transcript.words)
        return if (words === transcript.words) transcript else transcript.copy(words = words)
    }
}
