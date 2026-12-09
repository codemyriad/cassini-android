package io.codemyriad.cassini.engine.cohere

import io.codemyriad.cassini.core.Failure
import io.codemyriad.cassini.core.UserFacingException
import io.codemyriad.cassini.core.models.ModelCatalog
import io.codemyriad.cassini.core.requireUser
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Frame-by-frame Silero VAD v6.3 probability stream (512 samples per frame at 16 kHz). */
interface FrameProbabilityVad : AutoCloseable {
    fun probability(frame512: FloatArray): Float
    fun reset()
}

/**
 * Native Silero VAD v6.3 wrapper over `libcassini_silero_vad.so` and the bundled `libonnxruntime.so` (D-1352).
 *
 * Verifies the pinned weight SHA-256 (`ModelCatalog.sileroVad.sha256`) before loading, never just the filename.
 */
class SileroFrameVad(
    modelPath: String,
    expectedSha256: String? = ModelCatalog.sileroVad.sha256,
) : FrameProbabilityVad {
    private var handle: Long

    init {
        val file = File(modelPath)
        requireUser(file.isFile, Failure.MODEL)
        if (expectedSha256 != null) {
            WeightVerification.verifyFileSha256(file, expectedSha256, "Silero VAD")
        }
        SileroFrameVadNative.ensureLoaded()
        handle = SileroFrameVadNative.nativeOpen(file.absolutePath)
        requireUser(handle != 0L, Failure.MODEL)
    }

    override fun probability(frame512: FloatArray): Float {
        check(handle != 0L) { "SileroFrameVad is closed" }
        require(frame512.size == FRAME_SAMPLES) { "Expected $FRAME_SAMPLES samples, got ${frame512.size}" }
        return SileroFrameVadNative.nativeProbability(handle, frame512)
    }

    override fun reset() {
        val h = handle
        if (h != 0L) SileroFrameVadNative.nativeReset(h)
    }

    override fun close() {
        val h = handle
        handle = 0L
        if (h != 0L) SileroFrameVadNative.nativeClose(h)
    }

    companion object {
        const val FRAME_SAMPLES: Int = 512

        fun isAvailable(): Boolean = runCatching { SileroFrameVadNative.ensureLoaded() }.isSuccess
    }
}

internal object SileroFrameVadNative {
    private val loaded: Boolean by lazy {
        System.loadLibrary("onnxruntime")
        System.loadLibrary("cassini_silero_vad")
        true
    }

    fun ensureLoaded() {
        loaded
    }

    @JvmStatic external fun nativeOpen(modelPath: String): Long

    @JvmStatic external fun nativeProbability(handle: Long, frame: FloatArray): Float

    @JvmStatic external fun nativeReset(handle: Long)

    @JvmStatic external fun nativeClose(handle: Long)
}

/** Verifies pinned model weight SHA-256 digests before native inference (D-1352). */
object WeightVerification {
    private const val BUFFER_BYTES = 65_536

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_BYTES)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun verifyFileSha256(file: File, expectedSha256: String, label: String) {
        val actual = try {
            sha256(file)
        } catch (error: IOException) {
            throw UserFacingException(Failure.MODEL, "$label weight read failed").apply { initCause(error) }
        }
        if (!actual.equals(expectedSha256, ignoreCase = true)) {
            throw UserFacingException(
                Failure.MODEL,
                "$label weight hash mismatch: expected $expectedSha256, got $actual",
            )
        }
    }
}
