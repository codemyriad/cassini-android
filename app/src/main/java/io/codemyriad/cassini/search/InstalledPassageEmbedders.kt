package io.codemyriad.cassini.search

import io.codemyriad.cassini.core.models.ModelCatalog
import io.codemyriad.cassini.core.models.ModelCheck
import io.codemyriad.cassini.core.search.PromptTokenizer
import io.codemyriad.cassini.data.search.PassageEmbedder
import io.codemyriad.cassini.data.search.PassageEmbedders
import io.codemyriad.cassini.engine.search.EmbeddingNative
import java.io.File

/** The same monitor protects native calls, retirement of a download and the handoff to speech processing. */
class InstalledPassageEmbedders(
    private val root: File,
    private val installed: () -> Boolean,
    private val mayInfer: () -> Boolean,
) : PassageEmbedders {
    private val descriptor = ModelCatalog.SEMANTIC_SEARCH
    private var active: Installed? = null

    @Synchronized
    override fun current(): PassageEmbedder? {
        if (!installed()) return null
        return active ?: Installed().also { active = it }
    }

    @Synchronized
    fun releaseSession() {
        active?.release()
    }

    @Synchronized
    fun retire() {
        active?.apply {
            release()
            if (processor != 0L) EmbeddingNative.closeTokenizer(processor)
        }
        active = null
    }

    private inner class Installed : PassageEmbedder {
        var processor = 0L
        private var session = 0L
        private val check = ModelCheck()
        override val modelRevision = descriptor.sourceSha256
        override val tokenizer = PromptTokenizer { prompt ->
            synchronized(this@InstalledPassageEmbedders) {
                check(active === this && installed()) { "Embedding model retired" }
                if (processor == 0L) {
                    check.require(descriptor, root)
                    processor = EmbeddingNative.openTokenizer(descriptor.path(root, "tokenizer.model"))
                }
                EmbeddingNative.encode(processor, prompt.toByteArray(Charsets.UTF_8))
            }
        }

        override fun embed(inputIds: LongArray): FloatArray = synchronized(this@InstalledPassageEmbedders) {
            check(active === this && installed() && mayInfer()) { "Embedding inference suspended" }
            if (session == 0L) session = EmbeddingNative.openSession(descriptor.path(root, "model_quantized.onnx"))
            EmbeddingNative.embed(session, inputIds)
        }

        override fun release() = synchronized(this@InstalledPassageEmbedders) {
            if (session != 0L) EmbeddingNative.closeSession(session)
            session = 0
        }
    }
}
