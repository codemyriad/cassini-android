package io.codemyriad.cassini.core.llm

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Outputs of the reference harness (`codemyriad/cassini-summary-llm` 9243820: `bin/summary_harness.py`,
 * `bin/fast_title.py`, `bin/transcript_compress.py`) for fixed inputs, so the Kotlin port is checked against the
 * reference itself. Regenerate it from that repository when the reference harness changes.
 */
internal object HarnessParity {
    val json: JSONObject by lazy {
        val stream = checkNotNull(HarnessParity::class.java.getResourceAsStream("/llm/harness-parity.json")) {
            "Missing parity fixture"
        }
        JSONObject(stream.use { it.readBytes().toString(Charsets.UTF_8) })
    }

    fun sha256(text: String): String =
        MessageDigest.getInstance(
            "SHA-256"
        ).digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    fun JSONArray.strings(): List<String> = List(length()) { getString(it) }

    fun JSONArray.objects(): List<JSONObject> = List(length()) { getJSONObject(it) }

    fun JSONObject.stringOrNull(key: String): String? = if (isNull(key)) null else getString(key)
}

/** A scripted backend: replies in order and records every request. */
internal class FakeBackend(
    vararg replies: LlmCompletion,
    private val thinking: (Int) -> Int = { it },
) : LlmBackend {
    private val queue = ArrayDeque(replies.toList())
    val requests = ArrayList<LlmRequest>()

    override fun effectiveThinkingBudget(requested: Int): Int = thinking(requested)

    override fun complete(request: LlmRequest): LlmCompletion {
        requests += request
        return queue.removeFirstOrNull() ?: error("Unexpected request ${requests.size}")
    }
}
