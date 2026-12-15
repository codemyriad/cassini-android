package io.codemyriad.cassini.engine.llm

import io.codemyriad.cassini.core.llm.LlamaLaunch
import io.codemyriad.cassini.core.llm.LlmBackend
import io.codemyriad.cassini.core.llm.LlmCompletion
import io.codemyriad.cassini.core.llm.LlmRequest
import org.json.JSONObject

interface SummarySession : LlmBackend, AutoCloseable {
    fun load(path: String, launch: LlamaLaunch)
    fun stop()
}

/** Single owner, from load through both titles and summary. Only stop may race the owner. */
class LlamaSession(private val model: String) : SummarySession {
    private var handle = LlamaNative.create()

    override fun load(path: String, launch: LlamaLaunch) {
        // Both phone tiers disable thinking. Never silently run an unbounded thinking model.
        require(launch.thinkingBudget == 0)
        LlamaNative.load(handle, path.toByteArray(), launch.ctxSize, launch.kvCache.toByteArray(), launch.flashAttn)
    }

    override fun countTokens(text: String): Int = LlamaNative.count(handle, text.toByteArray())

    override fun complete(request: LlmRequest): LlmCompletion {
        val body = request.toChatCompletionJson(model).toString().toByteArray()
        val reply = JSONObject(LlamaNative.complete(handle, body).decodeToString())
        return LlmCompletion(
            reply.getString("content"),
            if (reply.getBoolean("length")) LlmCompletion.FINISH_LENGTH else "stop",
            reply.getInt("prompt"),
            reply.getInt("tokens"),
        )
    }

    /** Instrumentation only. Arm after load, then wait on the stopping thread while the owner decodes. */
    fun pauseDecodeForTest() = LlamaNative.pauseDecode(handle)

    fun awaitDecodeForTest(): Boolean = LlamaNative.awaitDecode(handle)

    @Synchronized
    override fun stop() {
        if (handle != 0L) LlamaNative.stop(handle)
    }

    @Synchronized
    override fun close() {
        LlamaNative.release(handle)
        handle = 0L
    }
}

private object LlamaNative {
    init {
        System.loadLibrary("cassini_capability")
        System.loadLibrary(library())
    }

    private external fun library(): String
    external fun create(): Long
    external fun load(handle: Long, path: ByteArray, size: Int, kv: ByteArray, flash: Boolean)
    external fun count(handle: Long, text: ByteArray): Int
    external fun complete(handle: Long, request: ByteArray): ByteArray
    external fun pauseDecode(handle: Long)
    external fun awaitDecode(handle: Long): Boolean
    external fun stop(handle: Long)
    external fun release(handle: Long)
}
