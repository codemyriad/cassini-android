package io.codemyriad.cassini.core.asr

/**
 * The Cohere final transcription profile (D-1352, GNOME PR #511 `docs/cohere-final.md`).
 *
 * [VAD_FINAL] (`cohere-vad-final-v1`) is the single canonical profile: keep the original SpeechGate spans and apply
 * the offline final-text language label. The opt-in `cohere-final-v1` selective context joining profile was retired
 * (D-1390 / D-1394: no significant held-out WER gain, extra Stop-time re-decode work), so [of] no longer knows its
 * id: a stored preference or checkpoint naming it selects or falls back to [DEFAULT].
 */
enum class CohereFinalProfile(val id: String) {
    VAD_FINAL("cohere-vad-final-v1"),
    ;

    companion object {
        val DEFAULT: CohereFinalProfile = VAD_FINAL

        fun of(value: String?): CohereFinalProfile? = entries.firstOrNull { it.id == value }

        /** A stored or requested profile id; absent, unknown or retired ids select [DEFAULT]. */
        fun select(value: String?): CohereFinalProfile = of(value) ?: DEFAULT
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

/** Per-track metadata for placing Cohere words on the session clock and filtering them by presence/ownership. */
data class CohereTrackContext(
    val offsetMs: Double = 0.0,
    val presence: List<SampleRange>? = null,
    val ownershipWindows: List<OwnershipWindow>? = null,
)

/** Constants shared by the Cohere final transcription pipeline. */
object CohereFinal {
    /** Canonical decode sample rate of Cohere Transcribe 2 Nano and its SpeechGate spans. */
    const val RATE: Int = 16_000
}
