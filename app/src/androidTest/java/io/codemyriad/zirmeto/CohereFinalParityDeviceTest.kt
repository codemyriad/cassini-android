package io.codemyriad.zirmeto

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import io.codemyriad.zirmeto.core.asr.CohereFinal
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.data.AppPaths
import io.codemyriad.zirmeto.engine.cohere.CohereDecoder
import io.codemyriad.zirmeto.engine.cohere.CohereFinalRecognizer
import io.codemyriad.zirmeto.engine.cohere.SileroFrameVad
import io.codemyriad.zirmeto.engine.cohere.TranscribeNative
import io.codemyriad.zirmeto.engine.job.Recognizer
import io.codemyriad.zirmeto.test.CiSmoke
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Instrumented native parity test for D-1352: exercises the packaged `libzirmeto_silero_vad.so` and
 * `libzirmeto_transcribe.so` JNI libraries against the pinned GNOME `cohere-final-v1` Italian fixture.
 *
 * [nativeLibrariesAndFixturesArePackaged] runs in `@CiSmoke` on every CI emulator (including x86_64) to verify
 * native library loading and fixture packaging. [nativeItalianFixtureMatchesPinnedGnomeOutput] runs end-to-end
 * native inference whenever the arm64 Cohere runtime and pinned GGUF + Silero VAD weights are provisioned on device.
 * It runs `cohere-vad-final-v1`, the single profile since D-1394: the fixture was recorded with the retired
 * `cohere-final-v1` profile, which decoded both spans as one, so only the language and the words' text are compared,
 * not their timings (each span is decoded on its own).
 */
class CohereFinalParityDeviceTest {
    @CiSmoke
    @Test
    fun nativeLibrariesAndFixturesArePackaged() {
        assertTrue("libzirmeto_silero_vad.so must load on every supported ABI", SileroFrameVad.isAvailable())
        // libzirmeto_transcribe.so is arm64-only; checking available must succeed without crashing on x86_64.
        TranscribeNative.available

        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val wavBytes = assets.open(WAV_ASSET).use { it.readBytes() }
        assertTrue("italian.wav fixture must be non-empty", wavBytes.size > WAV_HEADER_BYTES)
        val expected = JSONObject(assets.open(EXPECTED_ASSET).bufferedReader().use { it.readText() })
        val expectedTranscript = expected.getJSONObject("transcript")
        assertEquals("it", expectedTranscript.getString("language"))
        assertTrue(expectedTranscript.getJSONArray("items").length() > 0)
        assertTrue(expected.getJSONArray("segments").length() > 0)
    }

    @Test
    fun nativeItalianFixtureMatchesPinnedGnomeOutput() {
        assumeTrue("libzirmeto_silero_vad.so unavailable", SileroFrameVad.isAvailable())
        assumeTrue("libzirmeto_transcribe.so unavailable on this ABI", TranscribeNative.available)

        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        val modelRoot = AppPaths(targetContext.filesDir, targetContext.cacheDir).modelRoot
        assumeTrue("Silero VAD v6.3 weights not provisioned", ModelCatalog.VAD.ready(modelRoot))
        assumeTrue("Cohere Nano GGUF weights not provisioned", ModelCatalog.COHERE_NANO.ready(modelRoot))

        val vadPath = ModelCatalog.VAD.path(modelRoot, ModelCatalog.VAD.artifacts.single().name)
        val modelPath = ModelCatalog.COHERE_NANO.path(modelRoot, ModelCatalog.COHERE_NANO.artifacts.single().name)

        val testContext = InstrumentationRegistry.getInstrumentation().context
        val pcm = readWavAsset(testContext, WAV_ASSET)
        val expected = JSONObject(testContext.assets.open(EXPECTED_ASSET).bufferedReader().use { it.readText() })
        val expectedTranscript = expected.getJSONObject("transcript")
        val expectedLang = expectedTranscript.getString("language")
        val expectedItems = expectedTranscript.getJSONArray("items")
        val durationMs = pcm.size * MILLIS_PER_SECOND / CohereFinal.RATE

        val recognizer = CohereFinalRecognizer(
            style = TranscriptStyle.VERBATIM,
            openDecoder = {
                CohereDecoder(
                    model = modelPath,
                    style = TranscriptStyle.VERBATIM,
                    runtime = TranscribeNative,
                    expectedSha256 = ModelCatalog.COHERE_NANO_REVISION,
                )
            },
            openVad = { SileroFrameVad(vadPath) },
            callbacks = Recognizer.Callbacks(
                onChunk = { _, _, words ->
                    words.copy(words = words.words.map { it.copy(speaker = "source") })
                },
                onStage = { _, _, _ -> },
                onProgress = {},
            ),
            pcmScratch = File.createTempFile("cohere-parity-", ".f32", targetContext.cacheDir),
        )
        val transcript = recognizer.use { rec ->
            rec.accept(pcm, pcm.size)
            rec.finish(durationMs)
        }

        assertEquals(expectedLang, transcript.language)
        assertEquals(parseExpectedWords(expectedItems).map { it.first() }, transcript.words.map { it.text })
    }

    private fun parseExpectedWords(expectedItems: JSONArray): List<List<String>> = buildList {
        for (i in 0 until expectedItems.length()) {
            val word = expectedItems.getJSONObject(i)
            val row = listOf(
                word.getString("text"),
                word.getLong("startMs").toString(),
                word.getLong("endMs").toString(),
                word.optString("speaker", "source"),
            )
            add(row)
        }
    }

    private fun readWavAsset(context: Context, assetPath: String): FloatArray {
        val bytes = context.assets.open(assetPath).use { it.readBytes() }
        val pcmBytes = bytes.size - WAV_HEADER_BYTES
        val count = pcmBytes / Short.SIZE_BYTES
        val buf = ByteBuffer.wrap(bytes, WAV_HEADER_BYTES, pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(count) { buf.short.toFloat() / PCM16_SCALE }
    }

    private companion object {
        const val WAV_ASSET = "cohere-final-v1/italian.wav"
        const val EXPECTED_ASSET = "cohere-final-v1/italian-final.json"
        const val WAV_HEADER_BYTES = 44
        const val PCM16_SCALE = 32_768f
        const val MILLIS_PER_SECOND = 1_000L
    }
}
