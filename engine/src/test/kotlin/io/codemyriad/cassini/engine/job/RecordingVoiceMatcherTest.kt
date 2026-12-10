package io.codemyriad.cassini.engine.job

import io.codemyriad.cassini.core.audio.PcmAudio
import io.codemyriad.cassini.core.audio.PcmSource
import io.codemyriad.cassini.core.audio.source
import io.codemyriad.cassini.core.speakers.PrintWindow
import io.codemyriad.cassini.core.speakers.Voice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingVoiceMatcherTest {
    @Test fun livePromotionAndStopReuseDependOnExactEvidence() {
        val samples = FloatArray(64_000) { 0.5f }
        val audio = PcmAudio(samples, 16_000).source()
        val voices = FakeVoices(mutableListOf())
        val alex = Voice("v", "Alex", JobProvenance.PRINT_MODEL, floatArrayOf(1f), 1, 4.0, 0, 0)
        voices.people = listOf(alex)
        var calls = 0
        val cache = RecordingPrintCache(object : PrintExtractor {
            override fun compute(
                audio: PcmSource,
                windows: Map<String, List<PrintWindow>>,
                active: () -> Unit,
            ): Map<String, ExtractedPrint> {
                calls++
                return windows.mapValues { floatArrayOf(1f) to 4.0 }
            }
        })
        val matcher = RecordingVoiceMatcher(voices, cache)
        fun windows(samples: Int) = mapOf("s" to listOf(PrintWindow(0, samples)))
        assertTrue(matcher.labels(audio, windows(63_999)) {}.isEmpty())
        assertEquals(0, calls)
        assertEquals(mapOf("s" to "Alex"), matcher.labels(audio, windows(64_000)) {})
        voices.people = emptyList()
        assertTrue(matcher.labels(audio, windows(64_000)) {}.isEmpty())
        cache.compute(audio, windows(64_000)) {}
        assertEquals(1, calls)
        samples[0] = 0f
        cache.compute(audio, windows(64_000)) {}
        assertEquals(2, calls)
    }
}
