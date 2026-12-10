package io.codemyriad.cassini.core.search

import java.math.BigInteger
import java.time.LocalDate

/**
 * One passage's identity across recordings. Ties break by [recordingId] as unsigned UTF-8 bytes, then by numeric
 * [ordinal] (D119, "Retrieval").
 */
data class PassageId(val recordingId: String, val ordinal: Int) : Comparable<PassageId> {
    private val bytes: ByteArray by lazy(LazyThreadSafetyMode.NONE) { recordingId.toByteArray(Charsets.UTF_8) }

    override fun compareTo(other: PassageId): Int {
        val byId = compareUnsigned(bytes, other.bytes)
        return if (byId != 0) byId else ordinal.compareTo(other.ordinal)
    }

    private companion object {
        const val BYTE_MASK = 0xff

        fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
            for (i in 0 until minOf(a.size, b.size)) {
                val diff = (a[i].toInt() and BYTE_MASK) - (b[i].toInt() and BYTE_MASK)
                if (diff != 0) return diff
            }
            return a.size - b.size
        }
    }
}

/** An exact, reduced, positive fused score. [toString] is `numerator/denominator`, as in the shared vectors. */
class RrfScore private constructor(val numerator: Long, val denominator: Long) : Comparable<RrfScore> {
    /** This score plus `1 / (K + rank)` for a one-based [rank]. */
    fun plusRank(rank: Int): RrfScore {
        require(rank >= 1) { "ranks are one-based" }
        val other = HybridSearch.K.toLong() + rank
        return of(
            Math.addExact(Math.multiplyExact(numerator, other), denominator),
            Math.multiplyExact(denominator, other),
        )
    }

    override fun compareTo(other: RrfScore): Int = try {
        Math.multiplyExact(numerator, other.denominator).compareTo(Math.multiplyExact(other.numerator, denominator))
    } catch (_: ArithmeticException) {
        BigInteger.valueOf(numerator).multiply(BigInteger.valueOf(other.denominator))
            .compareTo(BigInteger.valueOf(other.numerator).multiply(BigInteger.valueOf(denominator)))
    }

    override fun equals(other: Any?): Boolean =
        other is RrfScore && numerator == other.numerator && denominator == other.denominator

    override fun hashCode(): Int = 31 * numerator.hashCode() + denominator.hashCode()

    override fun toString(): String = "$numerator/$denominator"

    fun toDouble(): Double = numerator.toDouble() / denominator

    companion object {
        val ZERO = RrfScore(0, 1)

        private fun of(numerator: Long, denominator: Long): RrfScore {
            val divisor = gcd(numerator, denominator)
            return RrfScore(numerator / divisor, denominator / divisor)
        }

        private tailrec fun gcd(a: Long, b: Long): Long = if (b == 0L) a else gcd(b, a % b)
    }
}

/**
 * A cached passage as search sees it: its identity, its **original** source speaker, and its relevance in each
 * list (null when the passage is not a candidate of that list; larger ranks higher, negative cosines included).
 */
data class ScoredPassage(val id: PassageId, val speaker: String, val lexical: Double?, val dense: Double?)

/**
 * The current state of one recording, resolved at query time (never cached with the passages): whether it is
 * visible, its local recorded date, its speaker resolution after D24 merges, and its resolved background voices.
 */
data class RecordingState(
    val visible: Boolean,
    val date: LocalDate?,
    val resolved: Map<String, String> = emptyMap(),
    val background: Set<String> = emptySet(),
) {
    /** The current speaker of a passage's original [speaker]; unmapped IDs resolve to themselves. */
    fun resolve(speaker: String): String = resolved[speaker] ?: speaker
}

/** A current speaker of one recording, the `speaker` argument of `search_passages`. */
data class SpeakerRef(val recordingId: String, val id: String)

/** The optional filters of `search_passages(query, speaker?, date_from?, date_to?, recording_id?)`. */
data class PassageFilters(
    val speaker: SpeakerRef? = null,
    val dateFrom: LocalDate? = null,
    val dateTo: LocalDate? = null,
    val recordingId: String? = null,
)

/** One fused result: the passage and its exact reciprocal rank fusion score. */
data class FusedPassage(val id: PassageId, val score: RrfScore)

/**
 * Passage-level hybrid retrieval (D119, "Retrieval"): filters and current metadata applied **before** either list
 * is ranked, then lexical/dense reciprocal rank fusion with `k = 60`. O(n log n) in the candidates.
 */
object HybridSearch {
    const val K = 60

    /** Whether [passage] of a recording in [state] may be ranked under [filters] (visibility, background, filters). */
    fun eligible(passage: ScoredPassage, state: RecordingState?, filters: PassageFilters): Boolean {
        if (state == null || !state.visible) return false
        val recording = passage.id.recordingId
        val speaker = state.resolve(passage.speaker)
        val date = state.date
        return speaker !in state.background &&
            (filters.speaker == null || filters.speaker == SpeakerRef(recording, speaker)) &&
            (filters.recordingId == null || filters.recordingId == recording) &&
            (filters.dateFrom == null || (date != null && date >= filters.dateFrom)) &&
            (filters.dateTo == null || (date != null && date <= filters.dateTo))
    }

    /**
     * Fused results for a non-empty [query] (ASCII-trimmed; an empty query has no rows) over [passages], with the
     * current [recordings] by ID. [limit] applies after fusion.
     */
    fun search(
        query: String,
        passages: List<ScoredPassage>,
        recordings: Map<String, RecordingState>,
        filters: PassageFilters = PassageFilters(),
        limit: Int = Int.MAX_VALUE,
    ): List<FusedPassage> = search(query, passages, { recordings[it.id.recordingId] }, filters, limit)

    /** [search] with the current state of each passage's recording from [stateOf]. */
    fun search(
        query: String,
        passages: List<ScoredPassage>,
        stateOf: (ScoredPassage) -> RecordingState?,
        filters: PassageFilters = PassageFilters(),
        limit: Int = Int.MAX_VALUE,
    ): List<FusedPassage> {
        if (PassageChunker.trimAscii(query).isEmpty() || reversed(filters)) return emptyList()
        return fuse(passages.filter { eligible(it, stateOf(it), filters) }, limit)
    }

    /** Reversed date bounds return no rows. */
    fun reversed(filters: PassageFilters): Boolean =
        filters.dateFrom != null && filters.dateTo != null && filters.dateFrom > filters.dateTo

    /** Reciprocal rank fusion of already eligible [candidates]: each list ranked independently, ties by identity. */
    fun fuse(candidates: List<ScoredPassage>, limit: Int = Int.MAX_VALUE): List<FusedPassage> {
        val scores = HashMap<PassageId, RrfScore>()
        for (channel in listOf(ScoredPassage::lexical, ScoredPassage::dense)) {
            candidates.filter { channel(it)?.takeUnless(Double::isNaN) != null }
                .sortedWith(compareByDescending<ScoredPassage> { channel(it) }.thenBy { it.id })
                .forEachIndexed { index, passage ->
                    scores[passage.id] = (scores[passage.id] ?: RrfScore.ZERO).plusRank(index + 1)
                }
        }
        return scores.entries
            .sortedWith(compareByDescending<Map.Entry<PassageId, RrfScore>> { it.value }.thenBy { it.key })
            .asSequence()
            .take(limit)
            .map { FusedPassage(it.key, it.value) }
            .toList()
    }
}

/**
 * D24 speaker merges as `search_passages` replays them: the ordered `speakerMerges` of the current meeting metadata,
 * resolving chains to their final target. A merge naming an unknown speaker, or whose source is already merged, is
 * ignored; a merge back into itself (a cycle) leaves the source unmerged.
 */
object SpeakerMergeReplay {
    data class Merge(val from: String, val into: String)

    fun resolve(speakers: List<String>, merges: List<Merge>): Map<String, String> {
        val parents = LinkedHashMap<String, String>()
        speakers.forEach { parents[it] = it }

        fun root(speaker: String): String {
            var current = speaker
            while (parents.getValue(current) != current) {
                val parent = parents.getValue(current)
                parents[current] = parents.getValue(parent)
                current = parent
            }
            return current
        }

        for (merge in merges) {
            if (merge.from in parents && merge.into in parents && root(merge.from) == merge.from) {
                parents[merge.from] = root(merge.into)
            }
        }
        return parents.keys.associateWith(::root)
    }
}
