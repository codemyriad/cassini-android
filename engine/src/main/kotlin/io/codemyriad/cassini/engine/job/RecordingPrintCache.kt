package io.codemyriad.cassini.engine.job

import io.codemyriad.cassini.core.audio.PcmSource
import io.codemyriad.cassini.core.speakers.PrintWindow
import io.codemyriad.cassini.core.speakers.SpeakerBudget
import java.nio.ByteBuffer
import java.security.MessageDigest

/** Owned by one verified CAM++ adapter. Calls run serially under NativeBudget. Nothing is written to disk. */
class RecordingPrintCache(private val delegate: PrintExtractor) : PrintExtractor {
    private data class Entry(val signature: ByteArray, val print: ExtractedPrint)
    private val latest = LinkedHashMap<String, Entry>()

    override fun computeLive(
        audio: PcmSource,
        windows: Map<String, List<PrintWindow>>,
        active: () -> Unit,
    ): Map<String, ExtractedPrint> {
        val prints = delegate.compute(audio, windows, active)
        for ((id, print) in prints) {
            val key = signature(audio, windows.getValue(id), active)
            latest.remove(id)
            latest[id] = Entry(key, print)
            if (latest.size > SpeakerBudget.MAX_SPEAKERS) latest.remove(latest.keys.first())
        }
        return prints
    }

    override fun compute(
        audio: PcmSource,
        windows: Map<String, List<PrintWindow>>,
        active: () -> Unit,
    ): Map<String, ExtractedPrint> {
        val reused = mutableMapOf<String, ExtractedPrint>()
        for ((id, spans) in windows) {
            val entry = latest[id] ?: continue
            if (entry.signature.contentEquals(signature(audio, spans, active))) reused[id] = entry.print
        }
        val missing = windows - reused.keys
        val fresh = if (missing.isEmpty()) emptyMap() else delegate.compute(audio, missing, active)
        return windows.keys.mapNotNull { id -> (reused[id] ?: fresh[id])?.let { id to it } }.toMap()
    }

    private fun signature(audio: PcmSource, spans: List<PrintWindow>, active: () -> Unit): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteBuffer.allocate(BLOCK * Float.SIZE_BYTES)
        fun addInt(value: Int) {
            buffer.clear()
            buffer.putInt(value)
            digest.update(buffer.array(), 0, Int.SIZE_BYTES)
        }
        addInt(audio.sampleRate)
        for (span in spans) {
            addInt(span.endSample - span.startSample)
            var start = span.startSample
            while (start < span.endSample) {
                active()
                val count = minOf(BLOCK, span.endSample - start)
                buffer.clear()
                buffer.asFloatBuffer().put(audio.read(start, count))
                digest.update(buffer.array(), 0, count * Float.SIZE_BYTES)
                start += count
            }
        }
        return digest.digest()
    }

    private companion object {
        const val BLOCK = 4096
    }
}
