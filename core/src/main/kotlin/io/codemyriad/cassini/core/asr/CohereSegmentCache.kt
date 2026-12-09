package io.codemyriad.cassini.core.asr

import io.codemyriad.cassini.core.format.Word
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Raw PCM-keyed segment cache for Cohere finalization (`docs/cohere-final.md` step 3, D-1352).
 *
 * A cache hit replaces ONLY raw `transcribe_run` inference under the exact `(modelIdentity, pcmSha256, sampleCount)`
 * key; placement, clamping, presence filtering, candidate acceptance/rejection, and final text language labeling
 * always run on the result. Corrupt or stale entries (e.g. another model/runtime identity) are ignored as misses.
 */
interface CohereRawCache {
    fun get(modelIdentity: String, pcmSha256: String, sampleCount: Int): List<Word>?

    fun put(modelIdentity: String, pcmSha256: String, sampleCount: Int, words: List<Word>)

    object Empty : CohereRawCache {
        override fun get(modelIdentity: String, pcmSha256: String, sampleCount: Int): List<Word>? = null
        override fun put(modelIdentity: String, pcmSha256: String, sampleCount: Int, words: List<Word>) = Unit
    }
}

/** Key helper and SHA-256 of canonical little-endian float32 PCM (matching GNOME `samples.astype("<f4").tobytes()`). */
object CohereSegmentKey {
    private val SHA_HEX = Regex("[0-9a-f]{64}")
    private const val CHUNK_SAMPLES = 4096

    fun pcmSha256(samples: FloatArray, start: Int = 0, length: Int = samples.size - start): String {
        require(start >= 0 && length >= 0 && start + length <= samples.size) { "Invalid PCM slice" }
        val digest = MessageDigest.getInstance("SHA-256")
        val chunk = ByteArray(minOf(length, CHUNK_SAMPLES) * Float.SIZE_BYTES)
        val buf = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN)
        var offset = start
        val end = start + length
        while (offset < end) {
            val count = minOf(CHUNK_SAMPLES, end - offset)
            buf.clear()
            for (i in 0 until count) {
                buf.putFloat(samples[offset + i])
            }
            digest.update(chunk, 0, count * Float.SIZE_BYTES)
            offset += count
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun isValidKey(modelIdentity: String, pcmSha256: String, sampleCount: Int): Boolean =
        modelIdentity.isNotBlank() && SHA_HEX.matches(pcmSha256) && sampleCount > 0

    fun isValidWords(words: List<Word>): Boolean = words.all { word ->
        word.text.isNotBlank() && word.startMs >= 0L && word.endMs >= word.startMs
    }
}

/** In-memory raw segment cache, used in unit tests and within a single job run. */
class InMemoryCohereRawCache : CohereRawCache {
    private data class Key(val modelIdentity: String, val pcmSha256: String, val sampleCount: Int)

    private val entries = LinkedHashMap<Key, List<Word>>()

    override fun get(modelIdentity: String, pcmSha256: String, sampleCount: Int): List<Word>? {
        val valid = CohereSegmentKey.isValidKey(modelIdentity, pcmSha256, sampleCount)
        val found = if (valid) entries[Key(modelIdentity, pcmSha256, sampleCount)] else null
        return found?.takeIf(CohereSegmentKey::isValidWords)?.map { it.copy() }
    }

    override fun put(modelIdentity: String, pcmSha256: String, sampleCount: Int, words: List<Word>) {
        if (!CohereSegmentKey.isValidKey(modelIdentity, pcmSha256, sampleCount)) return
        if (!CohereSegmentKey.isValidWords(words)) return
        entries[Key(modelIdentity, pcmSha256, sampleCount)] = words.map { it.copy() }
    }
}

/**
 * File-backed raw segment cache (`work/cohere-segments.json`). Any I/O or format corruption degrades cleanly to
 * empty misses and never fails transcription.
 */
class FileCohereRawCache(private val file: File, private val modelIdentity: String) : CohereRawCache {
    private val memory = InMemoryCohereRawCache()
    private var loaded = false

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        if (!file.isFile) return
        try {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val map = root.takeIf { it.optString("model") == modelIdentity }?.optJSONObject("entries")
            if (map != null) loadEntries(map)
        } catch (_: Exception) {
            // Corrupt or stale cache is ignored; cold decoding is authoritative.
        }
    }

    private fun loadEntries(map: JSONObject) {
        for (key in map.keys()) {
            val entry = map.optJSONObject(key)
            val arr = entry?.optJSONArray("words")
            val words = arr?.let(::parseWords)
            if (entry != null && words != null) {
                memory.put(modelIdentity, entry.optString("pcmSha256"), entry.optInt("sampleCount", -1), words)
            }
        }
    }

    override fun get(modelIdentity: String, pcmSha256: String, sampleCount: Int): List<Word>? {
        if (modelIdentity != this.modelIdentity) return null
        ensureLoaded()
        return memory.get(modelIdentity, pcmSha256, sampleCount)
    }

    override fun put(modelIdentity: String, pcmSha256: String, sampleCount: Int, words: List<Word>) {
        if (modelIdentity != this.modelIdentity) return
        ensureLoaded()
        memory.put(modelIdentity, pcmSha256, sampleCount, words)
    }

    fun save(entries: Map<Pair<String, Int>, List<Word>>) {
        try {
            file.parentFile?.mkdirs()
            val map = buildEntriesJson(entries)
            val root = JSONObject().put("model", modelIdentity).put("entries", map)
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(root.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: IOException) {
            // Cache persistence is best-effort only.
        }
    }

    private fun buildEntriesJson(entries: Map<Pair<String, Int>, List<Word>>): JSONObject {
        val map = JSONObject()
        for ((key, words) in entries) {
            val (sha, count) = key
            if (!CohereSegmentKey.isValidKey(modelIdentity, sha, count) || !CohereSegmentKey.isValidWords(words)) {
                continue
            }
            val arr = JSONArray()
            words.forEach { w ->
                arr.put(JSONObject().put("startMs", w.startMs).put("endMs", w.endMs).put("text", w.text))
            }
            map.put("$sha:$count", JSONObject().put("pcmSha256", sha).put("sampleCount", count).put("words", arr))
        }
        return map
    }

    private fun parseWords(arr: JSONArray): List<Word>? {
        val out = ArrayList<Word>(arr.length())
        var valid = true
        for (i in 0 until arr.length()) {
            val word = parseWord(arr.optJSONObject(i))
            if (word == null) {
                valid = false
                break
            }
            out += word
        }
        return if (valid) out else null
    }

    private fun parseWord(item: JSONObject?): Word? {
        if (item == null) return null
        val start = item.optLong("startMs", -1L)
        val end = item.optLong("endMs", -1L)
        val text = item.optString("text", "")
        val valid = start >= 0L && end >= start && text.isNotBlank()
        return if (valid) Word(DEFAULT_SPEAKER, start, end, text) else null
    }

    companion object {
        private const val DEFAULT_SPEAKER = "source"
    }
}
