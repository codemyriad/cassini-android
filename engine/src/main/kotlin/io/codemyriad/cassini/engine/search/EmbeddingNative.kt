package io.codemyriad.cassini.engine.search

interface EmbeddingRuntime {
    fun openTokenizer(path: String): Long
    fun encode(handle: Long, utf8: ByteArray): LongArray
    fun closeTokenizer(handle: Long)
    fun openSession(path: String): Long
    fun embed(session: Long, ids: LongArray): FloatArray
    fun closeSession(session: Long)
}

/** JNI for the verified D119 SentencePiece BPE and ONNX files. The caller owns both handles. */
object EmbeddingNative : EmbeddingRuntime {
    init {
        System.loadLibrary("cassini_embeddings")
    }

    external override fun openTokenizer(path: String): Long
    external override fun encode(handle: Long, utf8: ByteArray): LongArray
    external override fun closeTokenizer(handle: Long)
    external override fun openSession(path: String): Long
    external override fun embed(session: Long, ids: LongArray): FloatArray
    external override fun closeSession(session: Long)
}
