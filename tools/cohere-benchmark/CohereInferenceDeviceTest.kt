package io.codemyriad.zirmeto

import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.ModelCheck
import io.codemyriad.zirmeto.data.AppPaths
import io.codemyriad.zirmeto.engine.asr.WhistleDeviceCapability
import io.codemyriad.zirmeto.engine.cohere.ReferenceNative
import io.codemyriad.zirmeto.engine.cohere.TranscribeNative
import io.codemyriad.zirmeto.engine.cohere.TranscribeSession
import io.codemyriad.zirmeto.engine.cohere.TranscribeWords
import io.codemyriad.zirmeto.engine.cohere.WeightVerification
import io.codemyriad.zirmeto.qualification.HandsetQualificationAudit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Opt-in real-model benchmark. Build with -PcohereBenchmark and select this test explicitly. */
class CohereInferenceDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val power = context.getSystemService(PowerManager::class.java)
    private val args = InstrumentationRegistry.getArguments()

    @Test
    fun pairedInference() {
        val path = modelPath()
        val checks = measureModelChecks(File(path))
        val threads = args.getString("cohereThreads", "4").toInt().also { require(it in 1..8) }
        val pairs = args.getString("coherePairs", "6").toInt().also { require(it in 2..20 && it % 2 == 0) }
        val short = pcm("cohere-final-v1/italian.wav")
        val long = pcm("fleurs-it-short.wav")
        val cases = listOf(
            Clip(short.copyOf(40_000), false),
            Clip(short, true),
            Clip(long, false),
        )
        check(ReferenceNative.available && TranscribeNative.available)
        check(ReferenceNative.version() == TranscribeNative.version())
        val rows = JSONArray()
        ReferenceNative.open(path, threads).use { reference ->
            TranscribeNative.open(path, threads).use { candidate ->
                for (clip in cases) {
                    // Both libraries have their own sessions and the OS file cache is shared.
                    // Exclude warm-up. Reverse the order on alternate pairs to balance drift.
                    val expected = clip.run(reference).words
                    clip.run(candidate).checkSame(expected)
                    repeat(pairs) { index ->
                        val first = index % 2 == 0
                        val a = clip.run(if (first) reference else candidate)
                        val b = clip.run(if (first) candidate else reference)
                        a.checkSame(expected)
                        b.checkSame(expected)
                        rows.put(
                            JSONObject()
                                .put("samples", clip.samples.size)
                                .put("verbatim", clip.verbatim)
                                .put("words", expected.texts.size)
                                .put("referenceFirst", first)
                                .put("referenceUs", if (first) a.us else b.us)
                                .put("candidateUs", if (first) b.us else a.us)
                                .put("thermal", if (Build.VERSION.SDK_INT >= 29) power.currentThermalStatus else -1),
                        )
                    }
                    // Out-of-range JNI calls must discard the result before the next clip.
                    check(candidate.run(clip.samples, clip.samples.size + 1, null, false) != 0)
                    check(candidate.words().texts.isEmpty())
                }
                candidate.abort()
                check(candidate.run(short, short.size, null, false) != 0)
                check(candidate.words().texts.isEmpty())
            }
        }
        val report = JSONObject()
            .put("benchmark", "cohere-paired-v1")
            .put("device", Build.MODEL)
            .put("api", Build.VERSION.SDK_INT)
            .put("cpu", WhistleDeviceCapability.cpu().name)
            .put("threads", threads)
            .put("revision", ModelCatalog.COHERE_NANO_REVISION)
            .put("version", TranscribeNative.version())
            .put("modelChecks", checks)
            .put("pairs", rows)
        HandsetQualificationAudit.ReportStore.append(context.filesDir, report)
        val stream = "\nZIRMETO_HANDSET_QUAL_BEGIN:cohere\n$report\nZIRMETO_HANDSET_QUAL_END:cohere\n"
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", stream) })
    }

    /** Compare warm-file preflight costs independently of model loading, decoding and the download. */
    private fun measureModelChecks(file: File): JSONArray {
        val root = AppPaths(context.filesDir, context.cacheDir).modelRoot
        val model = ModelCatalog.COHERE_NANO
        val checks = JSONArray()
        repeat(6) { index ->
            val checker = ModelCheck()
            val start = SystemClock.elapsedRealtimeNanos()
            WeightVerification.verifyFileSha256(file, ModelCatalog.COHERE_NANO_REVISION, "Cohere")
            val hashed = SystemClock.elapsedRealtimeNanos()
            checker.require(model, root)
            check(model.ready(root))
            val ready = SystemClock.elapsedRealtimeNanos()
            checks.put(
                JSONObject()
                    .put("iteration", index)
                    .put("sha256Us", (hashed - start) / 1_000)
                    .put("installedUs", (ready - hashed) / 1_000),
            )
        }
        return checks
    }

    private fun modelPath(): String {
        val root = AppPaths(context.filesDir, context.cacheDir).modelRoot
        val model = ModelCatalog.COHERE_NANO
        if (!model.ready(root) && args.getString("downloadModels") == "true") {
            val store = (context.applicationContext as ZirmetoApplication).graph.models
            store.installSession(model) {
                if (!model.ready(root)) store.installModelBlocking(model) { _, _ -> }
            }
        }
        check(model.ready(root)) { "Install Cohere Nano or pass -e downloadModels true" }
        val path = model.path(root, ModelCatalog.COHERE_NANO_FILE)
        WeightVerification.verifyFileSha256(File(path), ModelCatalog.COHERE_NANO_REVISION, "Cohere")
        return path
    }

    private class Result(val words: TranscribeWords, val us: Long) {
        fun checkSame(expected: TranscribeWords) {
            check(words.texts.isNotEmpty())
            check(words.texts.contentEquals(expected.texts)) { "Word mismatch" }
            check(words.startsMs.contentEquals(expected.startsMs)) { "Start timestamp mismatch" }
            check(words.endsMs.contentEquals(expected.endsMs)) { "End timestamp mismatch" }
        }
    }

    private class Clip(val samples: FloatArray, val verbatim: Boolean) {
        fun run(session: TranscribeSession): Result {
            val start = SystemClock.elapsedRealtimeNanos()
            val status = session.run(samples, samples.size, null, verbatim)
            check(status == 0) { session.describe(status) }
            val words = session.words()
            return Result(words, (SystemClock.elapsedRealtimeNanos() - start) / 1_000)
        }
    }

    private fun pcm(path: String): FloatArray {
        // Both pinned mono 16 kHz PCM16 fixtures have a LIST chunk before their samples.
        val bytes = instrumentation.context.assets.open(path).use { it.readBytes() }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        check(buf.getShort(22).toInt() == 1 && buf.getInt(24) == 16_000 && buf.getShort(34).toInt() == 16)
        buf.position(12)
        while (buf.remaining() >= 8) {
            val chunk = buf.int
            val size = buf.int
            if (chunk == 0x61746164) return FloatArray(size / 2) { buf.short / 32768f }
            buf.position(buf.position() + size + size % 2)
        }
        error("No WAV data chunk")
    }
}
