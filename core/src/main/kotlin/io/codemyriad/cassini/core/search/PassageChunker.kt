package io.codemyriad.cassini.core.search

import io.codemyriad.cassini.core.format.Word

/**
 * One `turn-1` passage of a recording (cassini-ux D119, `contract/SEMANTIC-SEARCH.md`, "Passage extraction"): the
 * retained words of one same-speaker turn, cut at the word and token budgets.
 *
 * [speaker] is the **original** speaker ID of the source items (never a merged or display name, BUG-CLASSES #9);
 * [turns] holds the zero-based flat index of the first item of the source turn (a singleton list under `turn-1`);
 * [positions] are the flat `items[]` indices of the retained words, so a hit maps back to the transcript word
 * (BUG-CLASSES #5). [startMs] / [endMs] are the minimum start and maximum end of those words. [dense] is false for a
 * single word over the token budget: it is searchable lexically only.
 */
data class Passage(
    val ordinal: Int,
    val speaker: String,
    val turns: List<Int>,
    val positions: List<Int>,
    val text: String,
    val startMs: Long,
    val endMs: Long,
    val dense: Boolean,
)

/**
 * The complete token count of a prompted passage: BOS, the `title: none | text: ` prefix, [text] and EOS under the
 * pinned tokenizer ([EmbeddingRecipe.passageTokens]). Conformance fixtures substitute their token-count oracle.
 */
fun interface PassageTokens {
    fun count(text: String): Int

    companion object {
        /** No tokenizer installed: only the 120-word budget applies. Dense search is unavailable then. */
        val WORDS_ONLY = PassageTokens { 0 }
    }
}

/**
 * `turn-1` passage extraction (D119). Linear in the number of items: each group is partitioned once, and a passage
 * grows at most [MAX_WORDS] + 1 times before it is cut (BUG-CLASSES #1).
 */
object PassageChunker {
    /** `chunkerVersion` of the EmbedKey. Bump it with any change to passage boundaries. */
    const val VERSION = "turn-1"

    const val MAX_WORDS = 120
    const val MAX_TOKENS = 512

    /** A pause longer than this closes a group; a gap at least this long is a preferred cut. */
    const val PAUSE_MS = 2000L

    private val SENTENCE_END = charArrayOf('.', '!', '?', '。', '！', '？')
    private const val ASCII_SPACE = " \t\r\n\u000B\u000C"

    /** Trims ASCII whitespace only, as the contract requires (not Unicode spaces). */
    fun trimAscii(text: String): String = text.trim { it in ASCII_SPACE }

    /**
     * Passages of [items], the flat `cassini.words.v1` `items[]` array in file order (null for a null body), in
     * emission order with zero-based ordinals. [tokens] counts the complete prompted sequence.
     */
    fun chunk(items: List<Word>?, tokens: PassageTokens): List<Passage> {
        val out = ArrayList<Passage>()
        if (items.isNullOrEmpty()) return out
        var first = 0
        while (first < items.size) {
            val speaker = items[first].speaker
            var end = first
            while (end < items.size && items[end].speaker == speaker) end++
            turn(items, first, end, tokens, out)
            first = end
        }
        return out
    }

    private class Retained(val text: String, val startMs: Long, val endMs: Long, val index: Int)

    /** One source turn: items [from] until [until], all with the same original speaker. */
    private fun turn(items: List<Word>, from: Int, until: Int, tokens: PassageTokens, out: MutableList<Passage>) {
        val speaker = items[from].speaker
        var group = ArrayList<Retained>()
        var groupEnd = Long.MIN_VALUE
        for (index in from until until) {
            val item = items[index]
            val text = trimAscii(item.text)
            if (text.isEmpty()) continue
            if (group.isNotEmpty() && item.startMs - groupEnd > PAUSE_MS) {
                partition(speaker, from, group, tokens, out)
                group = ArrayList()
            }
            groupEnd = if (group.isEmpty()) item.endMs else maxOf(groupEnd, item.endMs)
            group.add(Retained(text, item.startMs, item.endMs, index))
        }
        partition(speaker, from, group, tokens, out)
    }

    private fun partition(
        speaker: String,
        turnId: Int,
        words: List<Retained>,
        tokens: PassageTokens,
        out: MutableList<Passage>,
    ) {
        var first = 0
        while (first < words.size) {
            var stop = first
            var boundary = -1
            val text = StringBuilder()
            while (stop < words.size && fits(stop + 1 - first, text, words[stop].text, tokens)) {
                if (stop > first) text.append(' ')
                text.append(words[stop].text)
                stop++
                if (stop < words.size && isBoundary(words[stop - 1], words[stop])) boundary = stop
            }
            val cut = when {
                stop == words.size -> words.size
                boundary >= 0 -> boundary
                else -> maxOf(stop, first + 1)
            }
            emit(speaker, turnId, words.subList(first, cut), tokens, out)
            first = cut
        }
    }

    /** Whether the prefix of [count] words, [prefix] plus [next], stays within both budgets (both inclusive). */
    private fun fits(count: Int, prefix: CharSequence, next: String, tokens: PassageTokens): Boolean {
        if (count > MAX_WORDS) return false
        val candidate = if (prefix.isEmpty()) next else "$prefix $next"
        return tokens.count(candidate) <= MAX_TOKENS
    }

    private fun isBoundary(previous: Retained, next: Retained): Boolean =
        previous.text.last() in SENTENCE_END || next.startMs - previous.endMs >= PAUSE_MS

    private fun emit(
        speaker: String,
        turnId: Int,
        words: List<Retained>,
        tokens: PassageTokens,
        out: MutableList<Passage>,
    ) {
        val text = words.joinToString(" ") { it.text }
        out += Passage(
            ordinal = out.size,
            speaker = speaker,
            turns = listOf(turnId),
            positions = words.map { it.index },
            text = text,
            startMs = words.minOf { it.startMs },
            endMs = words.maxOf { it.endMs },
            dense = words.size <= MAX_WORDS && tokens.count(text) <= MAX_TOKENS,
        )
    }
}
