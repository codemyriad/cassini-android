package io.codemyriad.cassini.engine.search

/** JNI for the verified D119 SentencePiece BPE and ONNX files. The caller owns both handles. */
object EmbeddingNative {
    init {
        System.loadLibrary("cassini_embeddings")
    }

    external fun openTokenizer(path: String): Long
    external fun encode(handle: Long, utf8: ByteArray): LongArray
    external fun closeTokenizer(handle: Long)
    external fun openSession(path: String): Long
    external fun embed(session: Long, ids: LongArray): FloatArray
    external fun closeSession(session: Long)
}
