package io.codemyriad.cassini.engine.cohere

import io.codemyriad.cassini.core.Failure
import io.codemyriad.cassini.core.UserFacingException
import io.codemyriad.cassini.core.audio.PcmAudio
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Cohere Transcribe 2 Nano behind the WordDecoder seam (D-1341), over [FakeTranscribe]: offline, no native library. */
class CohereDecoderTest {
    @get:Rule val folder = TemporaryFolder()

    private val modelFile by lazy { folder.newFile("cohere.gguf").absolutePath }

    private fun model(): String = modelFile

    private val audio = PcmAudio(FloatArray(48_000) { 0.1f }, 16_000)

    @Test fun eachDecodeRunsTheSpanWithItsPaddingAndKeepsTheWordTimes() {
        val runtime = FakeTranscribe()
        CohereDecoder(model(), runtime, threads = 3, expectedSha256 = null).use { decoder ->
            val words = decoder.decode(audio, 16_000, 16_000, headPad = 8_000, tailPad = 8_000)
            val run = runtime.runs.single()
            assertEquals(32_000, run.size)
            assertEquals(0f, run[7_999])
            assertEquals(0.1f, run[8_000])
            assertEquals(0f, run[24_000])
            // Times stay relative to the padded buffer: WordGate.offsetDecoderWords removes the head pad.
            assertEquals(listOf("w0", "w1."), words.map { it.word.text })
            assertEquals(listOf(100L, 1100L), words.map { it.word.startMs })
            assertNull(runtime.languages.single())
        }
        assertEquals(3, runtime.opened!!.second)
        assertEquals(1, runtime.closes)
    }

    @Test fun theWholeRecordingIsPassedWithoutACopy() {
        val runtime = FakeTranscribe()
        CohereDecoder(model(), runtime, threads = 1, language = "it", expectedSha256 = null).use { decoder ->
            decoder.decode(audio, 0, audio.samples.size, 0, 0)
        }
        assertEquals(48_000, runtime.runs.single().size)
        assertEquals("it", runtime.languages.single())
    }

    @Test fun aPhoneWithoutTheRuntimeOrTheFileFailsAsAMissingModel() {
        val noRuntime = assertThrows(UserFacingException::class.java) {
            CohereDecoder(model(), FakeTranscribe(available = false), expectedSha256 = null)
        }
        assertEquals(Failure.MODEL, noRuntime.failure)
        val noFile = assertThrows(UserFacingException::class.java) {
            CohereDecoder(File(folder.root, "missing.gguf").absolutePath, FakeTranscribe(), expectedSha256 = null)
        }
        assertEquals(Failure.MODEL, noFile.failure)
        val refused = assertThrows(UserFacingException::class.java) {
            CohereDecoder(model(), FakeTranscribe(loadStatus = 7), expectedSha256 = null)
        }
        assertEquals(Failure.MODEL, refused.failure)
    }

    @Test fun wrongWeightHashIsRejectedEvenWhenFilenameMatches() {
        val file = folder.newFile("cohere-transcribe-2.0-nano-Q4_K_M.gguf").apply { writeText("wrong weights") }
        val runtime = FakeTranscribe()
        val error = assertThrows(UserFacingException::class.java) {
            CohereDecoder(file.absolutePath, runtime, threads = 1)
        }
        assertEquals(Failure.MODEL, error.failure)
        assertNull(runtime.opened)
    }

    @Test fun truncatedOutputIsKeptAndAFailedRunFails() {
        val runtime = FakeTranscribe(runStatus = 18)
        val warnings = mutableListOf<String>()
        CohereDecoder(model(), runtime, threads = 1, warn = { warnings += it }, expectedSha256 = null).use { decoder ->
            assertEquals(3, decoder.decode(audio, 0, audio.samples.size, 0, 0).size)
            assertEquals(1, warnings.size)
            runtime.runStatus = 4
            val failed = assertThrows(UserFacingException::class.java) {
                decoder.decode(audio, 0, audio.samples.size, 0, 0)
            }
            assertEquals(Failure.UNKNOWN, failed.failure)
        }
    }

    @Test fun anInterruptedThreadStopsBeforeTheRun() {
        val runtime = FakeTranscribe()
        CohereDecoder(model(), runtime, threads = 1, expectedSha256 = null).use { decoder ->
            Thread.currentThread().interrupt()
            try {
                val stopped = assertThrows(UserFacingException::class.java) {
                    decoder.decode(audio, 0, audio.samples.size, 0, 0)
                }
                assertEquals(Failure.CANCELLED, stopped.failure)
            } finally {
                Thread.interrupted()
            }
        }
        assertTrue(runtime.runs.isEmpty())
    }

    @Test fun closeIsSafeTwiceAndAbortReachesTheSession() {
        val runtime = FakeTranscribe()
        val decoder = CohereDecoder(model(), runtime, threads = 1, expectedSha256 = null)
        decoder.abort()
        decoder.close()
        decoder.close()
        assertEquals(1, runtime.aborts)
        assertEquals(1, runtime.closes)
    }

    @Test fun physicalCoresCountDistinctCoresPerPackage() {
        val sys = folder.newFolder("cpu")
        fun cpu(index: Int, pkg: Int, core: Int) {
            val topology = File(sys, "cpu$index/topology").apply { mkdirs() }
            File(topology, "physical_package_id").writeText("$pkg\n")
            File(topology, "core_id").writeText("$core\n")
        }
        // Two SMT siblings on core 0, and a second cluster whose core ids restart at 0.
        cpu(0, 0, 0)
        cpu(1, 0, 0)
        cpu(2, 0, 1)
        cpu(3, 1, 0)
        File(sys, "cpufreq").mkdirs()
        assertEquals(3, CohereDecoder.physicalCores(sys))
        assertEquals(Runtime.getRuntime().availableProcessors(), CohereDecoder.physicalCores(File(folder.root, "none")))
    }
}
