package io.codemyriad.cassini.core.asr

import io.codemyriad.cassini.core.format.Word
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.abs
import kotlin.math.floor

/**
 * Stage 4 of cassini-ux `contract/TRANSCRIPTION-PARITY.md` (D-1353): moves segment-relative recognizer words onto the
 * session clock (D55), clamps them to their recognition segment and the recording end (`HEAD-START-TRANSCRIPTION.md`
 * section 4.4, G11) and drops words whose midpoint falls outside the track's presence or source ownership (D52.2,
 * D63 #3). Whistle and Cohere Transcribe 2 Nano share it, so a raw cache hit and a cold decode are placed identically.
 * Pure integer-sample arithmetic: no session state, no locale, no wall clock.
 */
object TrackPlacement {
    const val RATE: Int = 16_000
    private const val MS_PER_SECOND: Long = 1000L
    private const val MS_PER_SECOND_DOUBLE: Double = 1000.0
    private const val HALF: Double = 0.5
    private const val MIDPOINT_SCALE: Long = 8L

    /**
     * D55 session frame at [rate] of a track starting at [offsetMs], rounded half away from zero in IEEE binary64
     * (`ms * rate / 1000`, matching GNOME `placement.frame` and Mac `TrackPlacement.frame`).
     */
    fun frame(offsetMs: Double, rate: Int = RATE): Long {
        val x = offsetMs * rate / MS_PER_SECOND_DOUBLE
        require(x.isFinite()) { "A track offset must be a finite number of milliseconds" }
        val magnitude = abs(x)
        val whole = floor(magnitude)
        val placed = whole.toLong() + if (magnitude - whole >= HALF) 1L else 0L
        return if (x < 0.0) -placed else placed
    }

    /** Session milliseconds of track 16 kHz sample [sample] (D55, floor division: a word never precedes its audio). */
    fun wordMs(offsetMs: Double, sample: Long): Long =
        Math.floorDiv((frame(offsetMs, RATE) + sample) * MS_PER_SECOND, RATE.toLong())

    /**
     * Places segment-relative words decoded from `[span.startSample, span.startSample + sampleCount)` onto the session
     * clock and clamps them to `[max(0, base), min(segmentEnd, audioEndMs)]` (GNOME `place_words`, cassini-ux
     * `reference.py:place_and_filter_words`). Edge whitespace is trimmed and a word left empty is dropped.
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
        val floorMs = maxOf(0L, base)
        val lastSample = minOf(span.endSample, span.startSample + sampleCount)
        var end = base + Math.floorDiv((lastSample - span.startSample) * MS_PER_SECOND, RATE.toLong())
        if (audioEndMs != null) {
            end = minOf(end, audioEndMs)
        }
        return rawWords.mapNotNull { word ->
            val text = word.text.trim()
            if (text.isEmpty()) return@mapNotNull null
            val start = minOf(end, maxOf(floorMs, base + word.startMs))
            val clampedEnd = maxOf(start, minOf(end, base + word.endMs))
            word.copy(speaker = speaker ?: word.speaker, startMs = start, endMs = clampedEnd, text = text)
        }
    }

    /**
     * D63 #3 presence and D52.2 source ownership filter. A word's track-relative midpoint in 16 kHz samples is
     * `8 * (startMs + endMs) - frame(offsetMs)`; it is kept when it lies in one of the sorted half-open [presence]
     * ranges (track samples; null means present throughout) and inside the session-clock [ownershipWindows] (null
     * means the source owns the whole track).
     */
    fun keepWords(
        words: List<Word>,
        presence: List<SampleRange>?,
        offsetMs: Double = 0.0,
        ownershipWindows: List<OwnershipWindow>? = null,
    ): List<Word> {
        if (presence == null && ownershipWindows == null) return words
        val origin = frame(offsetMs, RATE)
        val ownership = OwnershipMask(ownershipWindows, origin)
        return words.filter { word ->
            val middle = MIDPOINT_SCALE * (word.startMs + word.endMs) - origin
            inPresence(presence, middle) && ownership.containsSample(middle)
        }
    }

    internal fun inPresence(presence: List<SampleRange>?, sample: Long): Boolean {
        if (presence == null) return true
        val index = bisectRightStarts(presence, sample) - 1
        return index >= 0 && sample < presence[index].endSample
    }

    internal fun bisectRightStarts(ranges: List<SampleRange>, value: Long): Int {
        var lo = 0
        var hi = ranges.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (value < ranges[mid].startSample) hi = mid else lo = mid + 1
        }
        return lo
    }

    /**
     * Exact port of GNOME `FrameMask` (cassini-ux `reference.py:FrameMask`): session-clock ownership windows as track
     * sample ranges `[ceil((startMs - origin / 16) * 16), ceil((endMs - origin / 16) * 16))`, in exact decimal.
     */
    internal class OwnershipMask(windows: List<OwnershipWindow>?, placedOffsetSamples: Long) {
        private val ranges: List<Pair<Long, Long?>>?

        init {
            if (windows == null) {
                ranges = null
            } else {
                require(windows.size <= MAX_OWNERSHIP_WINDOWS) { "Invalid source ownership windows" }
                val offsetMsExact = BigDecimal.valueOf(placedOffsetSamples).divide(BigDecimal.valueOf(SAMPLES_PER_MS))
                val parsed = ArrayList<Pair<Long, Long?>>(windows.size)
                var previous = 0.0
                for (w in windows) {
                    require(previous != Double.POSITIVE_INFINITY && w.startMs >= previous) {
                        "Invalid source ownership window order"
                    }
                    val first = ceilSamples(BigDecimal.valueOf(w.startMs), offsetMsExact)
                    val end = w.endMs?.let { ceilSamples(BigDecimal.valueOf(it), offsetMsExact) }
                    parsed += first to end
                    previous = w.endMs ?: Double.POSITIVE_INFINITY
                }
                ranges = parsed
            }
        }

        /** True when one window covers all of `[first, end)` (`FrameMask.sections(first, n) == [(0, n)]`). */
        fun coversSingleRange(first: Long, end: Long): Boolean {
            val match = ranges?.let { list -> list.firstOrNull { (_, rEnd) -> rEnd == null || rEnd > first } }
            val matchEnd = match?.second
            return ranges == null || (match != null && match.first <= first && (matchEnd == null || matchEnd >= end))
        }

        /**
         * `FrameMask.contains_sample`: the first window ending after [sample], found by binary search over the sorted
         * ends (`bisect_right`), must start at or before it. Logarithmic, as it runs once per word.
         */
        fun containsSample(sample: Long): Boolean {
            val list = ranges ?: return true
            var lo = 0
            var hi = list.size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                val end = list[mid].second
                if (end != null && end <= sample) lo = mid + 1 else hi = mid
            }
            return lo < list.size && list[lo].first <= sample
        }

        private fun ceilSamples(ms: BigDecimal, offsetMs: BigDecimal): Long =
            ms.subtract(offsetMs).multiply(BigDecimal.valueOf(RATE.toLong()))
                .divide(BigDecimal.valueOf(MS_PER_SECOND), 0, RoundingMode.CEILING).longValueExact()

        private companion object {
            const val MAX_OWNERSHIP_WINDOWS: Int = 1001
            const val SAMPLES_PER_MS: Long = 16L
        }
    }
}
