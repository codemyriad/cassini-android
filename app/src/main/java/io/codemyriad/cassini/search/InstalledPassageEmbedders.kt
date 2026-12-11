package io.codemyriad.cassini.search

import io.codemyriad.cassini.core.models.ModelCatalog
import io.codemyriad.cassini.core.models.ModelCheck
import io.codemyriad.cassini.core.search.PromptTokenizer
import io.codemyriad.cassini.data.search.PassageEmbedder
import io.codemyriad.cassini.data.search.PassageEmbedders
import io.codemyriad.cassini.engine.search.EmbeddingNative
import io.codemyriad.cassini.engine.search.EmbeddingRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import java.io.File

/** The same monitor protects native calls, retirement of a download and the handoff to speech processing. */
class InstalledPassageEmbedders(
    private val root: File,
    private val installed: () -> Boolean,
    private val mayInfer: () -> Boolean,
    private val scope: CoroutineScope,
    private val modelCheck: ModelCheck,
    runtime: () -> EmbeddingRuntime = { EmbeddingNative },
) : PassageEmbedders {
    private val native by lazy(runtime)
    private val verification = Any()
    private val descriptor = ModelCatalog.SEMANTIC_SEARCH
    private var active: Installed? = null

    override fun current(): PassageEmbedder? = synchronized(verification) {
        if (!installed()) return null
        modelCheck.require(descriptor, root)
        synchronized(this) {
            if (installed()) active ?: Installed().also { active = it } else null
        }
    }

    @Synchronized
    fun releaseSession() {
        active?.release()
    }

    fun retire() = synchronized(verification) {
        synchronized(this) {
            active?.apply {
                release()
                if (processor != 0L) native.closeTokenizer(processor)
            }
            active = null
        }
    }

    private inner class Installed : PassageEmbedder {
        var processor = 0L
        private var session = 0L
        private var idle: Job? = null
        override val modelRevision = descriptor.sourceSha256
        override val tokenizer = PromptTokenizer { prompt ->
            synchronized(this@InstalledPassageEmbedders) {
                check(active === this && installed()) { "Embedding model retired" }
                if (processor == 0L) {
                    processor = native.openTokenizer(descriptor.path(root, "tokenizer.model"))
                }
                native.encode(processor, prompt.toByteArray(Charsets.UTF_8))
            }
        }

        override fun embed(inputIds: LongArray): FloatArray = synchronized(this@InstalledPassageEmbedders) {
            check(active === this && installed() && mayInfer()) { "Embedding inference suspended" }
            idle?.cancel()
            idle = null
            if (session == 0L) session = native.openSession(descriptor.path(root, "model_quantized.onnx"))
            native.embed(session, inputIds)
        }

        override fun embedQuery(inputIds: LongArray): FloatArray = synchronized(this@InstalledPassageEmbedders) {
            try {
                embed(inputIds)
            } finally {
                if (session != 0L) {
                    idle = scope.launch {
                        delay(QUERY_IDLE_MS)
                        synchronized(this@InstalledPassageEmbedders) {
                            if (idle === coroutineContext.job) release()
                        }
                    }
                }
            }
        }

        override fun release() = synchronized(this@InstalledPassageEmbedders) {
            idle?.cancel()
            idle = null
            if (session != 0L) native.closeSession(session)
            session = 0
        }
    }

    internal companion object {
        const val QUERY_IDLE_MS = 45_000L
    }
}
