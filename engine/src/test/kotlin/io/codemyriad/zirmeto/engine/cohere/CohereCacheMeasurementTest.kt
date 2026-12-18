package io.codemyriad.zirmeto.engine.cohere

import io.codemyriad.zirmeto.core.asr.CohereRawCache
import io.codemyriad.zirmeto.core.asr.CohereSpan
import io.codemyriad.zirmeto.core.asr.FileCohereRawCache
import io.codemyriad.zirmeto.core.format.Word
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** JVM timing of cold batch finalization with a fixed decoder result. No native libraries or model files are needed. */
class CohereCacheMeasurementTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun compareMissingDirectoryWithDisabledCache() {
        assumeTrue("Set ZIRMETO_MEASURE to run", System.getenv("ZIRMETO_MEASURE") != null)
        val spans = List(16) { CohereSpan(it * 128_000L, (it + 1) * 128_000L, "silence") }
        val pcm = FloatArray(spans.last().endSample.toInt()) { (it % 397) / 512f }
        val words = CohereDecode(listOf(Word("source", 0, 100, "Hello")), complete = true)
        fun finalize(cache: CohereRawCache) = CohereFinalPipeline.finalizeTrack(
            originalSpans = spans,
            readSlice = { start, end -> pcm.copyOfRange(start.toInt(), end.toInt()) },
            decodeRaw = { words },
            cache = cache,
            languageProvider = { null },
        )

        val expected = finalize(CohereRawCache.Empty)
        val cases = listOf(
            "fileMiss" to FileCohereRawCache(folder.root.resolve("absent")),
            "noCache" to CohereRawCache.Empty,
        )
        val timings = cases.associate { it.first to mutableListOf<Long>() }
        repeat(12) { round ->
            val ordered = if (round % 2 == 0) cases else cases.asReversed()
            for ((name, cache) in ordered) {
                val start = System.nanoTime()
                val result = finalize(cache)
                val elapsed = System.nanoTime() - start
                assertEquals(expected, result)
                if (round >= 3) timings.getValue(name).add(elapsed)
            }
        }
        for ((name, ns) in timings) {
            println("Cohere JVM batch 128 s $name median_ms=${ns.sorted()[ns.size / 2] / 1e6}")
        }
    }
}
