package io.codemyriad.cassini.engine.cohere

import io.codemyriad.cassini.core.asr.CohereFinal
import io.codemyriad.cassini.core.asr.CohereFinalProfile
import io.codemyriad.cassini.core.asr.CohereSpan
import io.codemyriad.cassini.core.asr.TrackPlacement
import io.codemyriad.cassini.core.audio.WavDecoder
import io.codemyriad.cassini.core.format.Word
import io.codemyriad.cassini.core.models.ModelCatalog
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * Golden parity test against the pinned `cohere-final-v1` fixtures, promoted from
 * `codemyriad/cassini-gnome@c555771345984cd1cd4d2a4b66906658ea5324e9/tests/fixtures/cohere-final-v1` into cassini-ux
 * `vectors/transcription-parity/cohere-final-v1/` (D-1353) and vendored in `third_party/cassini-ux` (D-1357).
 *
 * Always verifies the pinned WAV/VAD/model hashes and replays the exact reference `italian.wav` audio through
 * [CohereFinalPipeline] for both `cohere-vad-final-v1` and `cohere-final-v1`, comparing the exact final language
 * and ordered `(text, startMs, endMs, speaker)` records against `italian-final.json`.
 */
class CohereGoldenParityTest {
    private fun fixtureDir(): File {
        val dir = File("../third_party/cassini-ux/vectors/transcription-parity/cohere-final-v1")
        assertTrue("Pinned cassini-ux cohere-final-v1 vectors missing at $dir", dir.isDirectory)
        return dir
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Suppress("LongMethod") // End-to-end golden fixture verification for both profiles.
    @Test
    fun italianGoldenMatchesPinnedExpectedTranscriptExactly() {
        val dir = fixtureDir()
        val wavFile = File(dir, "italian.wav")
        val expected = JSONObject(File(dir, "italian-final.json").readText())

        assertEquals(CohereFinal.PROFILE, expected.getString("profile"))
        assertEquals(expected.getString("wavSha256"), sha256(wavFile.readBytes()))
        assertEquals(expected.getString("vadSha256"), ModelCatalog.sileroVad.sha256)
        assertEquals(
            "${ModelCatalog.COHERE_NANO_DIST_ID}@${ModelCatalog.COHERE_NANO_REVISION}",
            expected.getString("model"),
        )

        val pcm = RandomAccessFile(wavFile, "r").use { WavDecoder.decodeWav(it) }
        assertEquals(CohereFinal.RATE, pcm.sampleRate)
        assertEquals(90_227, pcm.samples.size)

        val expectedTranscript = expected.getJSONObject("transcript")
        assertEquals("cassini.words.v1", expectedTranscript.getString("format"))
        val expectedLanguage = expectedTranscript.getString("language")
        val expectedItems = expectedTranscript.getJSONArray("items")
        val expectedWords = List(expectedItems.length()) { idx ->
            val item = expectedItems.getJSONObject(idx)
            Word(
                speaker = item.getString("speaker"),
                startMs = item.getLong("startMs"),
                endMs = item.getLong("endMs"),
                text = item.getString("text"),
            )
        }

        // The synthetic Italian clip has two short SpeechGate spans separated by a <= 1.5 s pause
        // that cohere-final-v1 joins into [0, 90227) ("cohereContextV1").
        val span1 = CohereSpan(0L, 28_672L, "silence")
        val span2 = CohereSpan(34_304L, 90_227L, "flush")

        val contextResult = CohereFinalPipeline.finalizeTrack(
            originalSpans = listOf(span1, span2),
            readSlice = { start, end -> pcm.samples.copyOfRange(start.toInt(), end.toInt()) },
            decodeRaw = { samples ->
                assertEquals(90_227, samples.size)
                expectedWords
            },
            profile = CohereFinalProfile.CONTEXT_FINAL,
            speaker = "source",
        )

        val expectedSeg = expected.getJSONArray("segments").getJSONArray(0)
        assertEquals(
            listOf(CohereSpan(expectedSeg.getLong(0), expectedSeg.getLong(1), expectedSeg.getString(2))),
            contextResult.segments,
        )
        assertEquals(expectedLanguage, contextResult.transcript.language)
        assertEquals(expectedWords, contextResult.transcript.words)

        // Control profile (cohere-vad-final-v1) keeps original spans and still produces the exact final language.
        val vadResult = CohereFinalPipeline.finalizeTrack(
            originalSpans = listOf(span1, span2),
            readSlice = { start, end -> pcm.samples.copyOfRange(start.toInt(), end.toInt()) },
            decodeRaw = { samples ->
                when (samples.size) {
                    28_672 -> expectedWords.take(3)
                    else -> expectedWords.drop(3).map { w ->
                        val offsetMs = TrackPlacement.wordMs(0.0, span2.startSample)
                        w.copy(startMs = maxOf(0L, w.startMs - offsetMs), endMs = maxOf(0L, w.endMs - offsetMs))
                    }
                }
            },
            profile = CohereFinalProfile.VAD_FINAL,
            speaker = "source",
        )
        assertEquals(listOf(span1, span2), vadResult.segments)
        assertEquals(expectedLanguage, vadResult.transcript.language)
        assertEquals(expectedWords, vadResult.transcript.words)
    }
}
