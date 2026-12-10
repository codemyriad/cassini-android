package io.codemyriad.cassini.core.search

import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * The D119 `r2` embedding recipe (`contract/SEMANTIC-SEARCH.md`, "Embedding recipe"): the retrieval prompts, the
 * 256-dimensional MRL prefix quantized to signed int8 codes, and the exact cosine over those codes.
 */
object EmbeddingRecipe {
    /** `recipeVersion` of the EmbedKey. Bump it for a new prompt, tokenizer policy, vector representation or score. */
    const val VERSION = "r2"

    /** Prefix of every passage, final ASCII space included. */
    const val PASSAGE_PREFIX = "title: none | text: "

    /** Prefix of every query, final ASCII space included. */
    const val QUERY_PREFIX = "task: search result | query: "

    const val BOS = 2L
    const val EOS = 1L
    const val PAD = 0L

    /** The graph's `sentence_embedding` width. */
    const val OUTPUT_DIMENSIONS = 768

    /** The Matryoshka prefix kept and stored per passage. */
    const val DIMENSIONS = 256

    private const val CODE_MAX = 127.0
    private const val HALF = 0.5

    fun passagePrompt(text: String): String = PASSAGE_PREFIX + text

    /**
     * The model input of a prompt: BOS, the pinned tokenizer's IDs of the whole UTF-8 prompt, EOS. Null when the
     * complete sequence exceeds [PassageChunker.MAX_TOKENS]: such a query uses lexical search alone.
     */
    fun inputIds(tokenizer: PromptTokenizer, prompt: String): LongArray? {
        val ids = tokenizer.encode(prompt)
        if (ids.size + 2 > PassageChunker.MAX_TOKENS) return null
        return LongArray(ids.size + 2).also { sequence ->
            sequence[0] = BOS
            ids.copyInto(sequence, 1)
            sequence[sequence.size - 1] = EOS
        }
    }

    /** The chunker's budget check under [tokenizer]: BOS + the prompted passage + EOS. */
    fun passageTokens(tokenizer: PromptTokenizer): PassageTokens =
        PassageTokens { text -> tokenizer.encode(passagePrompt(text)).size + 2 }

    /** The prompt of a query, trimmed of ASCII whitespace; null for an empty query. */
    fun queryPrompt(query: String): String? {
        val trimmed = PassageChunker.trimAscii(query)
        return if (trimmed.isEmpty()) null else QUERY_PREFIX + trimmed
    }

    /**
     * The signed codes of one model output: the first [DIMENSIONS] components of the [OUTPUT_DIMENSIONS] embedding,
     * each `round(127 * x / max|x|)` with halves away from zero (equal to quantizing the L2-normalized prefix with
     * scale max|unit| / 127). Null when the output has the wrong width, any nonfinite component, or a zero prefix:
     * that passage or query has no dense search.
     */
    fun quantize(output: FloatArray): ByteArray? {
        val valid = output.size == OUTPUT_DIMENSIONS && output.all { it.isFinite() }
        val peak = if (valid) (0 until DIMENSIONS).maxOf { abs(output[it].toDouble()) } else 0.0
        return if (peak == 0.0) {
            null
        } else {
            ByteArray(DIMENSIONS) { i ->
                val x = output[i].toDouble()
                val magnitude = floor(CODE_MAX * abs(x) / peak + HALF).coerceAtMost(CODE_MAX)
                (if (x < 0) -magnitude else magnitude).toInt().toByte()
            }
        }
    }

    /**
     * The exact cosine of two code vectors: int32 dot and squared-norm accumulators, the norm product widened to
     * 64 bits before multiplying and divided in float64. Positive per-vector scales cancel.
     */
    fun cosine(a: ByteArray, b: ByteArray): Double {
        require(a.size == DIMENSIONS && b.size == DIMENSIONS) { "code vectors have $DIMENSIONS components" }
        return cosine(a, b, 0, squaredNorm(b, 0))
    }

    /** Sum of squares of the [DIMENSIONS] codes of [codes] starting at [offset]. */
    fun squaredNorm(codes: ByteArray, offset: Int): Int {
        var sum = 0
        for (i in offset until offset + DIMENSIONS) sum += codes[i] * codes[i]
        return sum
    }

    /**
     * The cosine of [query] against the vector at [offset] of a packed array of codes ([DIMENSIONS] bytes each),
     * given the squared norm of that vector. The brute-force scan over a whole index uses this directly.
     */
    fun cosine(query: ByteArray, packed: ByteArray, offset: Int, packedNorm: Int): Double {
        var dot = 0
        var queryNorm = 0
        for (i in 0 until DIMENSIONS) {
            val q = query[i].toInt()
            dot += q * packed[offset + i]
            queryNorm += q * q
        }
        return dot / sqrt(queryNorm.toLong().toDouble() * packedNorm.toLong().toDouble())
    }
}

/** The pinned SentencePiece BPE tokenizer of the installed model: IDs of a prompt, without BOS or EOS. */
fun interface PromptTokenizer {
    fun encode(prompt: String): LongArray
}

/**
 * The cache key of one recording's passages and vectors (D119, "Cache lifecycle"): lowercase hex SHA-256 of the
 * UTF-8, LF-joined `payloadSHA256`, `modelRevision`, `chunkerVersion` and `recipeVersion`, without a trailing LF.
 */
object EmbedKey {
    fun of(
        payloadSha256: String,
        modelRevision: String,
        chunkerVersion: String = PassageChunker.VERSION,
        recipeVersion: String = EmbeddingRecipe.VERSION,
    ): String = digest(listOf(payloadSha256, modelRevision, chunkerVersion, recipeVersion))

    fun digest(fields: List<String>): String =
        MessageDigest.getInstance("SHA-256").digest(fields.joinToString("\n").toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and BYTE_MASK) }

    private const val BYTE_MASK = 0xff
}
