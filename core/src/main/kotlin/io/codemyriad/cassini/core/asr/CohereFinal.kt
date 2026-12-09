package io.codemyriad.cassini.core.asr

import io.codemyriad.cassini.core.format.Word
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.abs
import kotlin.math.floor

/**
 * Approved Cohere final transcription profiles (D-1352, GNOME PR #511 `docs/cohere-final.md`).
 *
 * [VAD_FINAL] (`cohere-vad-final-v1`) is the default: keep the original SpeechGate spans and apply the offline
 * final-text language label. [CONTEXT_FINAL] (`cohere-final-v1`) is the opt-in selective context joining profile.
 */
enum class CohereFinalProfile(val id: String) {
    VAD_FINAL("cohere-vad-final-v1"),
    CONTEXT_FINAL("cohere-final-v1"),
    ;

    companion object {
        val DEFAULT: CohereFinalProfile = VAD_FINAL

        fun of(value: String?): CohereFinalProfile? = entries.firstOrNull { it.id == value }

        fun requireValid(value: String): CohereFinalProfile =
            requireNotNull(of(value)) { "Unknown Cohere final transcription profile: $value" }
    }
}

/** One half-open 16 kHz sample interval `[startSample, endSample)` on a track. */
data class CohereSpan(val startSample: Long, val endSample: Long, val reason: String = "") {
    init {
        require(startSample >= 0L && endSample >= startSample) {
            "Invalid sample span [$startSample, $endSample)"
        }
    }

    val sampleCount: Long get() = endSample - startSample
}

/** One half-open 16 kHz presence interval `[startSample, endSample)` on a track. */
data class SampleRange(val startSample: Long, val endSample: Long) {
    init {
        require(startSample >= 0L && endSample >= startSample) {
            "Invalid presence range [$startSample, $endSample)"
        }
    }
}

/** One half-open session-clock source ownership window `[startMs, endMs)` (null end is open). */
data class OwnershipWindow(val startMs: Double, val endMs: Double?) {
    init {
        require(startMs.isFinite() && startMs >= 0.0) { "Invalid ownership window start: $startMs" }
        if (endMs != null) {
            require(endMs.isFinite() && endMs > startMs) { "Invalid ownership window end: $endMs" }
        }
    }
}

/** Per-track metadata constraining selective context joins (`docs/cohere-final.md` step 2). */
data class CohereTrackContext(
    val offsetMs: Double = 0.0,
    val presence: List<SampleRange>? = null,
    val ownershipWindows: List<OwnershipWindow>? = null,
    val multiFile: Boolean = false,
    val physicalSpanHasOwnership: Boolean = false,
)

/**
 * Cassini Cohere Final v1 policy (`docs/cohere-final.md`, GNOME `cohere_final.py`).
 *
 * Pure integer-sample decisions with no live/session state, no locale hints, and no wall-clock budgets.
 */
object CohereFinal {
    const val DEFAULT: String = "cohere-vad-final-v1"
    const val PROFILE: String = "cohere-final-v1"
    val PROFILES: List<String> = listOf(DEFAULT, PROFILE)

    const val RATE: Int = 16_000
    const val SHORT: Long = 64_000L
    const val CAP: Long = 384_000L
    const val GAP: Long = 24_000L
    const val REASON: String = "cohereContextV1"
    private const val MAX_WORDS_PER_SECOND: Long = 8L
    private const val MS_PER_SECOND: Long = 1000L
    private const val MS_PER_SECOND_DOUBLE: Double = 1000.0
    private const val HALF: Double = 0.5
    private const val MIDPOINT_SCALE: Long = 8L
    private const val MAX_PERIOD: Int = 4
    private const val MIN_PERIOD_RUN: Int = 8
    private const val PERIOD_FACTOR: Int = 4
    private const val MAX_OWNERSHIP_WINDOWS: Int = 1001
    private const val SAMPLES_PER_MS: Long = 16L

    /**
     * D55 session frame at [rate] of a track starting at [offsetMs], rounded half away from zero in IEEE binary64
     * (`ms * rate / 1000`, matching GNOME `placement.frame` and Mac `TrackPlacement.frame`).
     */
    fun placementFrame(offsetMs: Double, rate: Int = RATE): Long {
        val x = offsetMs * rate / MS_PER_SECOND_DOUBLE
        require(x.isFinite()) { "A track offset must be a finite number of milliseconds" }
        val magnitude = abs(x)
        val whole = floor(magnitude)
        val placed = whole.toLong() + if (magnitude - whole >= HALF) 1L else 0L
        return if (x < 0.0) -placed else placed
    }

    /** Session milliseconds of track 16 kHz sample [sample] (D55, floor division). */
    fun wordMs(offsetMs: Double, sample: Long): Long =
        Math.floorDiv((placementFrame(offsetMs, RATE) + sample) * MS_PER_SECOND, RATE.toLong())

    /**
     * Places segment-relative words onto the session clock and clamps them to `[base, end]` as in GNOME `place_words`
     * (D55 / G11).
     */
    @Suppress("LongParameterList")
    fun placeWords(
        rawWords: List<Word>,
        span: CohereSpan,
        sampleCount: Long,
        offsetMs: Double = 0.0,
        audioEndMs: Long? = null,
        speaker: String? = null,
    ): List<Word> {
        val base = wordMs(offsetMs, span.startSample)
        val lastSample = minOf(span.endSample, span.startSample + sampleCount)
        var end = base + Math.floorDiv((lastSample - span.startSample) * MS_PER_SECOND, RATE.toLong())
        if (audioEndMs != null) {
            end = minOf(end, audioEndMs)
        }
        return rawWords.map { word ->
            val start = minOf(end, maxOf(base, base + word.startMs))
            val clampedEnd = maxOf(start, minOf(end, base + word.endMs))
            word.copy(
                speaker = speaker ?: word.speaker,
                startMs = start,
                endMs = clampedEnd,
            )
        }
    }

    /**
     * D63 #3 presence filter: keeps words whose midpoint (`8 * (startMs + endMs)`) lies in one of the sorted
     * `[startSample, endSample)` presence ranges on the 16 kHz session clock. Null presence keeps every word.
     */
    fun presentWords(words: List<Word>, presence: List<SampleRange>?): List<Word> = when {
        presence == null -> words
        presence.isEmpty() -> emptyList()
        else -> words.filter { word ->
            val middle = MIDPOINT_SCALE * (word.startMs + word.endMs)
            val index = bisectRightStarts(presence, middle) - 1
            index >= 0 && middle < presence[index].endSample
        }
    }

    /**
     * Partition one track's existing SpeechGate spans for `cohere-final-v1`. Never widens a singleton.
     *
     * Matches GNOME `cohere_final.py:groups` exactly.
     */
    fun groups(spans: List<CohereSpan>, context: CohereTrackContext = CohereTrackContext()): List<List<CohereSpan>> {
        val presence = context.presence
        val ownership = OwnershipMask(context.ownershipWindows, placementFrame(context.offsetMs, RATE))
        val discontinuousSource = context.multiFile || context.physicalSpanHasOwnership
        val result = ArrayList<List<CohereSpan>>()
        var group = ArrayList<CohereSpan>()
        for (span in spans) {
            val a = span.startSample
            val b = span.endSample
            if (group.isNotEmpty()) {
                val first = group.first().startSample
                val prevSpan = group.last()
                val prev = prevSpan.endSample
                val presenceHole = if (presence != null) {
                    val idx = bisectRightStarts(presence, first) - 1
                    idx < 0 || presence[idx].endSample < b
                } else {
                    false
                }
                val gap = a - prev
                val cannotJoin = discontinuousSource ||
                    gap !in 0L..GAP ||
                    b - first > CAP ||
                    minOf(prev - prevSpan.startSample, b - a) > SHORT ||
                    presenceHole ||
                    !ownership.coversSingleRange(first, b)
                if (cannotJoin) {
                    result += group
                    group = ArrayList()
                }
            }
            group += span
        }
        if (group.isNotEmpty()) result += group
        return result
    }

    /**
     * Candidate acceptance gate for a joined group (`docs/cohere-final.md` step 4, GNOME `cohere_final.py:accept`).
     *
     * Rejects empty output, word rate > 8 words/second, any word midpoint falling in a newly covered gap
     * (`8 * (startMs + endMs) - origin` in `[prev.endSample, next.startSample)`), or an exact periodic run of
     * `max(8, 4 * p)` consecutive word texts for period `p in 1..4` (case and punctuation significant).
     */
    fun accept(words: List<Word>, parts: List<CohereSpan>, offsetMs: Double = 0.0): Boolean {
        val duration = if (parts.isEmpty()) 0L else parts.last().endSample - parts.first().startSample
        val basicOk = words.isNotEmpty() &&
            parts.isNotEmpty() &&
            words.size.toLong() * RATE <= MAX_WORDS_PER_SECOND * duration
        if (!basicOk) return false
        val origin = placementFrame(offsetMs, RATE)
        val gaps = List(maxOf(0, parts.size - 1)) { i -> parts[i].endSample to parts[i + 1].startSample }
        val gapHit = words.any { word ->
            val mid = MIDPOINT_SCALE * (word.startMs + word.endMs) - origin
            gaps.any { (a, b) -> mid in a until b }
        }
        return !gapHit && !hasPeriodicRun(words.map { it.text })
    }

    private fun hasPeriodicRun(tokens: List<String>): Boolean {
        for (width in 1..MAX_PERIOD) {
            var run = width
            val limit = maxOf(MIN_PERIOD_RUN, PERIOD_FACTOR * width)
            for (i in width until tokens.size) {
                run = if (tokens[i] == tokens[i - width]) run + 1 else width
                if (run >= limit) return true
            }
        }
        return false
    }

    private fun bisectRightStarts(ranges: List<SampleRange>, value: Long): Int {
        var lo = 0
        var hi = ranges.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (value < ranges[mid].startSample) hi = mid else lo = mid + 1
        }
        return lo
    }

    /** Exact port of GNOME `FrameMask` for ownership continuity checks over `[first, end)`. */
    private class OwnershipMask(windows: List<OwnershipWindow>?, placedOffsetSamples: Long) {
        private val ranges: List<Pair<Long, Long?>>?

        init {
            if (windows == null) {
                ranges = null
            } else {
                require(windows.size <= MAX_OWNERSHIP_WINDOWS) { "Invalid source ownership windows" }
                val offsetMsExact = BigDecimal.valueOf(placedOffsetSamples).divide(BigDecimal.valueOf(SAMPLES_PER_MS))
                val rateBd = BigDecimal.valueOf(RATE.toLong())
                val thousand = BigDecimal.valueOf(MS_PER_SECOND)
                val parsed = ArrayList<Pair<Long, Long?>>(windows.size)
                var previous = 0.0
                for (w in windows) {
                    require(previous != Double.POSITIVE_INFINITY && w.startMs >= previous) {
                        "Invalid source ownership window order"
                    }
                    val first = ceilSamples(BigDecimal.valueOf(w.startMs), offsetMsExact, rateBd, thousand)
                    val end = w.endMs?.let { ceilSamples(BigDecimal.valueOf(it), offsetMsExact, rateBd, thousand) }
                    parsed += first to end
                    previous = w.endMs ?: Double.POSITIVE_INFINITY
                }
                ranges = parsed
            }
        }

        fun coversSingleRange(first: Long, end: Long): Boolean {
            val list = ranges ?: return true
            val match = list.firstOrNull { (_, rEnd) -> rEnd == null || rEnd > first }
            return match != null && match.first <= first && (match.second == null || match.second!! >= end)
        }

        private fun ceilSamples(ms: BigDecimal, offsetMs: BigDecimal, rate: BigDecimal, thousand: BigDecimal): Long =
            ms.subtract(offsetMs).multiply(rate).divide(thousand, 0, RoundingMode.CEILING).longValueExact()
    }
}
