package io.codemyriad.cassini.core.asr

import io.codemyriad.cassini.core.format.Word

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

        /** A stored or requested profile id; absent or unknown ids select [DEFAULT] (cassini-ux D-1353 vectors). */
        fun select(value: String?): CohereFinalProfile = of(value) ?: DEFAULT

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
    private const val MIDPOINT_SCALE: Long = 8L
    private const val MAX_PERIOD: Int = 4
    private const val MIN_PERIOD_RUN: Int = 8
    private const val PERIOD_FACTOR: Int = 4

    /**
     * Partition one track's existing SpeechGate spans for `cohere-final-v1`. Never widens a singleton.
     *
     * Matches GNOME `cohere_final.py:groups` exactly.
     */
    fun groups(spans: List<CohereSpan>, context: CohereTrackContext = CohereTrackContext()): List<List<CohereSpan>> {
        val presence = context.presence
        val ownership = TrackPlacement.OwnershipMask(context.ownershipWindows, TrackPlacement.frame(context.offsetMs))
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
                    val idx = TrackPlacement.bisectRightStarts(presence, first) - 1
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
        val origin = TrackPlacement.frame(offsetMs)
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
}
