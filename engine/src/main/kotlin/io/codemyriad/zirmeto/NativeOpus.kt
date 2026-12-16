package io.codemyriad.zirmeto

/**
 * libopus encoder state holds absolute pointers into the library's static tables, so it is never
 * saved: a resume primes a fresh encoder with the frames encoded last instead.
 *
 * libzirmeto_opus binds `Java_io_codemyriad_zirmeto_NativeOpus_*`, so the package and name must match it.
 */
internal object NativeOpus {
    init { System.loadLibrary("zirmeto_opus") }
    external fun create(): Long
    external fun lookahead(ptr: Long): Int
    external fun encode(ptr: Long, frame: FloatArray): ByteArray
    external fun destroy(ptr: Long)
}
