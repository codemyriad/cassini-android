package io.codemyriad.cassini.core.asr

import io.codemyriad.cassini.core.format.Transcript
import io.codemyriad.cassini.core.format.Word
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.exp

/**
 * Offline final-text language label (`docs/cohere-final.md` step 5, GNOME `cohere_language.py`).
 *
 * A narrow reader for the single hash-pinned fastText `lid.176.ftz` model (`PIN`). Not a general fastText
 * deserializer: only the exact bundled weights are accepted. Never uses OS locale, language hints, or ASR feedback.
 * A missing or corrupt language asset degrades metadata to `"und"` and never discards words.
 */
@Suppress("MagicNumber") // Fixed binary layout offsets and constants of the single pinned fastText lid.176.ftz file.
object CohereLanguage {
    const val PIN: String = "8f3472cfe8738a7b6099e8e999c3cbfae0dcd15696aac7d7738a8039db603e83"
    const val BLOCK: Int = 32
    const val MIN_REMAINDER: Int = 4
    const val MAX_TOKEN_SCALARS: Int = 128
    const val THRESHOLD: Double = 0.8
    const val RESOURCE_PATH: String = "/io/codemyriad/cassini/core/asr/lid.176.ftz"

    private const val FNV_OFFSET: Long = 2166136261L
    private const val FNV_PRIME: Long = 16777619L
    private const val BUCKET_MOD: Long = 2_000_000L
    private const val MIN_NGRAM: Int = 2
    private const val MAX_NGRAM: Int = 4
    private const val HEADER_OFFSET: Int = 64
    private const val VOCAB_OFFSET: Int = 92
    private const val SUBQUANTIZERS: Int = 8
    private const val CENTROIDS_PER_SUBQ: Int = 256
    private const val SUBQ_DIM: Int = 2

    @Volatile private var cached: Loaded? = null

    private class Loaded(val classifier: Classifier?)

    /** Signed-byte FNV-1a 32-bit hash matching fastText and GNOME `cohere_language.py:_hash`. */
    internal fun fnv1a(bytes: ByteArray): Long {
        var value = FNV_OFFSET
        for (b in bytes) {
            value = ((value xor b.toLong()) * FNV_PRIME) and 0xFFFFFFFFL
        }
        return value
    }

    /** Returns the cached classifier from the bundled `lid.176.ftz`, or null if missing/corrupt. */
    fun defaultClassifier(): Classifier? = cached?.classifier ?: synchronized(this) {
        cached?.classifier ?: loadDefaultClassifier().also { cached = Loaded(it) }
    }

    private fun loadDefaultClassifier(): Classifier? = try {
        val bytes = CohereLanguage::class.java.getResourceAsStream(RESOURCE_PATH)?.use { it.readBytes() }
            ?: throw IOException("Missing bundled language model resource $RESOURCE_PATH")
        Classifier.fromBytes(bytes)
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    /** Labels one block of tokens: the confident ISO label, or null to abstain. */
    fun interface BlockLabeler {
        fun label(words: List<String>): String?
    }

    /**
     * Stage 5 tokenization (cassini-ux `TRANSCRIPTION-PARITY.md` section 4.2): [text] split on Unicode whitespace,
     * without tokens over [MAX_TOKEN_SCALARS] scalars, the exact `</s>` or any `__label__` prefix.
     */
    fun tokens(text: String): List<String> = Evidence.splitUnicodeWhitespace(text).filterNot { token ->
        token.codePointCount(0, token.length) > MAX_TOKEN_SCALARS || token.startsWith("__label__") || token == "</s>"
    }

    /** Narrow reader for the exact hash-pinned `lid.176.ftz` binary format. */
    class Classifier
    @Suppress("LongParameterList")
    private constructor(
        private val vocab: Map<ByteKey, Int>,
        private val labels: Array<String>,
        private val buckets: Map<Int, Int>,
        private val embeddings: FloatArray,
        private val dim: Int,
        private val output: FloatArray,
        private val treeLeft: IntArray,
        private val treeRight: IntArray,
    ) : BlockLabeler {
        /** Returns the confident ISO label (posterior >= 0.8), or null to abstain. */
        override fun label(words: List<String>): String? {
            val ids = ArrayList<Int>(words.size * 6 + 1)
            for (word in words) {
                collectFeatures(word, ids)
            }
            collectFeatures(EOS_TOKEN, ids)
            if (ids.isEmpty()) return null
            val hidden = DoubleArray(dim)
            for (id in ids) {
                val base = id * dim
                for (d in 0 until dim) {
                    hidden[d] += embeddings[base + d].toDouble()
                }
            }
            val invCount = 1.0 / ids.size.toDouble()
            for (d in 0 until dim) {
                hidden[d] *= invCount
            }
            return walkHuffman(hidden)
        }

        private fun walkHuffman(hidden: DoubleArray): String? {
            val n = labels.size
            var node = 2 * n - 2
            var probability = 1.0
            while (node >= n) {
                val rowBase = (node - n) * dim
                var logit = 0.0
                for (d in 0 until dim) {
                    logit += output[rowBase + d].toDouble() * hidden[d]
                }
                probability /= 1.0 + exp(-abs(logit))
                if (probability < THRESHOLD) return null
                node = if (logit >= 0.0) treeRight[node - n] else treeLeft[node - n]
            }
            return labels[node]
        }

        private fun collectFeatures(token: String, out: MutableList<Int>) {
            val bytes = token.toByteArray(Charsets.UTF_8)
            vocab[ByteKey(bytes)]?.let { out += it }
            if (token == EOS_TOKEN) return
            val marked = "<$token>"
            val cps = marked.codePoints().toArray()
            for (i in cps.indices) {
                val maxLen = minOf(cps.size - i, MAX_NGRAM)
                for (n in MIN_NGRAM..maxLen) {
                    val sub = String(cps, i, n)
                    val bucket = (fnv1a(sub.toByteArray(Charsets.UTF_8)) % BUCKET_MOD).toInt()
                    buckets[bucket]?.let { out += it }
                }
            }
        }

        companion object {
            private const val EOS_TOKEN = "</s>"
            private const val LABEL_PREFIX = "__label__"

            @Suppress("LongMethod") // Exact binary deserialization of the single pinned fastText artifact.
            fun fromBytes(blob: ByteArray): Classifier {
                val digest = MessageDigest.getInstance("SHA-256").digest(blob).joinToString("") { "%02x".format(it) }
                require(digest == PIN) { "Unexpected fastText language model hash: $digest" }
                val buf = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN)
                val size = buf.getInt(HEADER_OFFSET)
                val nwords = buf.getInt(HEADER_OFFSET + 4)
                val nlabels = buf.getInt(HEADER_OFFSET + 8)
                val prune = buf.getLong(HEADER_OFFSET + 20).toInt()

                var off = VOCAB_OFFSET
                val vocab = HashMap<ByteKey, Int>(nwords * 4 / 3 + 1)
                val labels = ArrayList<String>(nlabels)
                val counts = LongArray(2 * nlabels - 1)
                var labelIdx = 0
                for (i in 0 until size) {
                    var end = off
                    while (blob[end].toInt() != 0) end++
                    val tokenBytes = blob.copyOfRange(off, end)
                    val count = buf.getLong(end + 1)
                    off = end + 10
                    if (i < nwords) {
                        vocab[ByteKey(tokenBytes)] = i
                    } else {
                        labels += String(tokenBytes, Charsets.US_ASCII).removePrefix(LABEL_PREFIX)
                        counts[labelIdx++] = count
                    }
                }

                val buckets = HashMap<Int, Int>(prune * 4 / 3 + 1)
                for (i in 0 until prune) {
                    val a = buf.getInt(off)
                    val b = buf.getInt(off + 4)
                    buckets[a] = nwords + b
                    off += 8
                }

                // Quantized input matrix: <BBqqi (22 bytes)
                val rows = buf.getLong(off + 2).toInt()
                val dim = buf.getLong(off + 10).toInt()
                val nbytes = buf.getInt(off + 18)
                off += 22
                val codesOff = off
                off += nbytes + 16
                val centroidsOff = off
                off += dim * CENTROIDS_PER_SUBQ * 4
                val normsOff = off
                off += rows + 16
                val scaleOff = off
                val scales = FloatArray(CENTROIDS_PER_SUBQ) { buf.getFloat(scaleOff + it * 4) }
                val centroids = FloatArray(dim * CENTROIDS_PER_SUBQ) { buf.getFloat(centroidsOff + it * 4) }

                val embeddings = FloatArray(rows * dim)
                for (r in 0 until rows) {
                    val normIdx = blob[normsOff + r].toInt() and 0xFF
                    val scale = scales[normIdx]
                    val rowBase = r * dim
                    val codeBase = codesOff + r * SUBQUANTIZERS
                    for (subq in 0 until SUBQUANTIZERS) {
                        val code = blob[codeBase + subq].toInt() and 0xFF
                        val cBase = (subq * CENTROIDS_PER_SUBQ + code) * SUBQ_DIM
                        embeddings[rowBase + subq * SUBQ_DIM] = centroids[cBase] * scale
                        embeddings[rowBase + subq * SUBQ_DIM + 1] = centroids[cBase + 1] * scale
                    }
                }

                off += CENTROIDS_PER_SUBQ * 4 + 1 + 16
                val output = FloatArray(nlabels * dim) { buf.getFloat(off + it * 4) }

                val treeLeft = IntArray(nlabels - 1)
                val treeRight = IntArray(nlabels - 1)
                var leaf = nlabels - 1
                var node = nlabels
                var countsSize = nlabels
                for (i in 0 until nlabels - 1) {
                    val pair0: Int
                    if (leaf >= 0 && (node >= countsSize || counts[leaf] < counts[node])) {
                        pair0 = leaf--
                    } else {
                        pair0 = node++
                    }
                    val pair1: Int
                    if (leaf >= 0 && (node >= countsSize || counts[leaf] < counts[node])) {
                        pair1 = leaf--
                    } else {
                        pair1 = node++
                    }
                    treeLeft[i] = pair0
                    treeRight[i] = pair1
                    counts[countsSize++] = counts[pair0] + counts[pair1]
                }

                return Classifier(vocab, labels.toTypedArray(), buckets, embeddings, dim, output, treeLeft, treeRight)
            }
        }
    }

    /** Independent per-track blocks; order of interleaving tracks is irrelevant (`cohere_language.py:Evidence`). */
    class Evidence(private val provider: () -> BlockLabeler? = CohereLanguage::defaultClassifier) {
        private val pending = LinkedHashMap<Any, MutableList<String>>()
        private val labels = LinkedHashSet<String>()

        private fun vote(block: List<String>, target: MutableSet<String> = labels) {
            if (block.size >= MIN_REMAINDER && target.size < 2) {
                provider()?.label(block)?.let { target += it }
            }
        }

        fun addWords(track: Any, words: List<Word>) {
            if (labels.size >= 2) return
            val block = pending.getOrPut(track) { ArrayList(BLOCK) }
            for (word in words) {
                addTextToBlock(word.text, block)
                if (labels.size >= 2) return
            }
        }

        fun addTexts(track: Any, texts: Iterable<String>) {
            if (labels.size >= 2) return
            val block = pending.getOrPut(track) { ArrayList(BLOCK) }
            for (text in texts) {
                addTextToBlock(text, block)
                if (labels.size >= 2) return
            }
        }

        private fun addTextToBlock(text: String, block: MutableList<String>) {
            for (token in tokens(text)) {
                block += token
                if (block.size == BLOCK) {
                    vote(block)
                    block.clear()
                    if (labels.size >= 2) return
                }
            }
        }

        /** Non-mutating language snapshot for intermediate checkpoints; never modifies [labels] or [pending]. */
        fun snapshot(): String {
            val copy = LinkedHashSet(labels)
            for (block in pending.values) {
                vote(block, copy)
            }
            return if (copy.size == 1) copy.first() else Transcript.UNDETERMINED
        }

        fun finish(): String {
            for (block in pending.values) {
                vote(block)
            }
            return if (labels.size == 1) labels.first() else Transcript.UNDETERMINED
        }

        companion object {
            /** Splits on Unicode whitespace (matching Python `str.split()`). */
            internal fun splitUnicodeWhitespace(text: String): List<String> {
                val tokens = ArrayList<String>()
                var i = 0
                val n = text.length
                while (i < n) {
                    val cp = text.codePointAt(i)
                    if (isUnicodeWhitespace(cp)) {
                        i += Character.charCount(cp)
                        continue
                    }
                    val start = i
                    while (i < n && !isUnicodeWhitespace(text.codePointAt(i))) {
                        i += Character.charCount(text.codePointAt(i))
                    }
                    tokens += text.substring(start, i)
                }
                return tokens
            }

            private fun isUnicodeWhitespace(cp: Int): Boolean =
                Character.isWhitespace(cp) || Character.isSpaceChar(cp)
        }
    }

    private class ByteKey(private val bytes: ByteArray) {
        private val hash = bytes.contentHashCode()
        override fun hashCode(): Int = hash
        override fun equals(other: Any?): Boolean = other is ByteKey && bytes.contentEquals(other.bytes)
    }
}
