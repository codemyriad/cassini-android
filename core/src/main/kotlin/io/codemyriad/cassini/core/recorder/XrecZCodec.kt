// Wire format codec for fixed XREZ v1 constants and bit-level PCM reconstruction.
@file:Suppress("MagicNumber", "LongParameterList")

package io.codemyriad.cassini.core.recorder

/**
 * Decoder for lossless `XREZ` v1 binary audio blocks streamed by `+XREC:GETZ`.
 * Matches firmware `open_fw/src/xrec_z.c` bit-for-bit.
 */
object XrecZCodec {
    const val KIND_RAW = 0
    const val KIND_CONST = 1
    const val KIND_RICE = 2
    const val KIND_END = 3
    private const val PART_SAMPLES = 128

    /**
     * Decodes a single XREZ wire payload of [wireLen] bytes at [wire] + [offset] into [rawLen] PCM/file bytes.
     * Throws [XrecException] ([XrecFailure.INTEGRITY]) on any malformed header field, truncated bitstream,
     * trailing garbage byte, or non-zero padding bit.
     */
    fun decode(
        wire: ByteArray,
        offset: Int,
        wireLen: Int,
        rawLen: Int,
        kindHdr: Int,
        param: Int,
    ): ByteArray {
        checkIntegrity(param == 0 && rawLen in 0..XrecLimits.GETZ_MAX_BLOCK && wireLen >= 0) {
            "Bad XREZ parameters raw=$rawLen wire=$wireLen param=$param"
        }
        checkIntegrity(offset >= 0 && offset + wireLen <= wire.size) {
            "XREZ slice out of bounds: offset=$offset wire=$wireLen size=${wire.size}"
        }
        return when (val kind = kindHdr and 0x07) {
            KIND_END -> {
                checkIntegrity(kindHdr == KIND_END && rawLen == 0 && wireLen == 0) { "Malformed XREZ END frame" }
                ByteArray(0)
            }
            KIND_RAW -> {
                checkIntegrity(kindHdr == KIND_RAW && rawLen > 0 && wireLen == rawLen) { "Malformed XREZ RAW frame" }
                wire.copyOfRange(offset, offset + wireLen)
            }
            KIND_CONST -> decodeConst(wire, offset, wireLen, rawLen, kindHdr)
            KIND_RICE -> decodeRice(wire, offset, wireLen, rawLen, kindHdr)
            else -> throw XrecException(XrecFailure.INTEGRITY, "Unsupported XREZ block kind $kind")
        }
    }

    private fun decodeConst(wire: ByteArray, offset: Int, wireLen: Int, rawLen: Int, kindHdr: Int): ByteArray {
        checkIntegrity(kindHdr == KIND_CONST && rawLen >= 2 && (rawLen and 1) == 0 && wireLen == 2) {
            "Malformed XREZ CONST frame"
        }
        val b0 = wire[offset]
        val b1 = wire[offset + 1]
        return ByteArray(rawLen).also { out ->
            for (i in 0 until rawLen step 2) {
                out[i] = b0
                out[i + 1] = b1
            }
        }
    }

    private fun decodeRice(wire: ByteArray, offset: Int, wireLen: Int, rawLen: Int, kindHdr: Int): ByteArray {
        checkIntegrity((kindHdr and 0x90) == 0 && wireLen in 1 until rawLen && rawLen >= 4) {
            "Malformed XREZ RICE header kind=0x${kindHdr.toString(16)} wire=$wireLen raw=$rawLen"
        }
        val ch = ((kindHdr ushr 3) and 1) + 1
        val order = (kindHdr ushr 5) and 3
        val frameBytes = 2 * ch
        checkIntegrity(rawLen % frameBytes == 0) { "Unaligned XREZ RICE rawLen=$rawLen ch=$ch" }
        val nFrames = rawLen / frameBytes
        checkIntegrity(nFrames > order) { "Too few frames ($nFrames) for XREZ order $order" }

        val out = ByteArray(rawLen)
        val br = BitReader(wire, offset, offset + wireLen)
        for (c in 0 until ch) {
            decodeChannel(br, out, c, ch, nFrames, order)
        }
        br.finish()
        return out
    }

    private fun decodeChannel(
        br: BitReader,
        out: ByteArray,
        chIndex: Int,
        nCh: Int,
        nFrames: Int,
        order: Int,
    ) {
        var s1 = 0
        var s2 = 0
        var s3 = 0
        var i = 0
        while (i < order) {
            val s = (br.readBits(16) shl 16) shr 16
            storeSample(out, i, chIndex, nCh, s)
            s3 = s2
            s2 = s1
            s1 = s
            i++
        }
        while (i < nFrames) {
            val k = br.readBits(4)
            val pLen = minOf(PART_SAMPLES, nFrames - i)
            repeat(pLen) {
                val zz = readResidual(br, k)
                val mask = -(zz and 1)
                val ures = ((zz ushr 1) xor mask) and 0xFFFF
                val pred = predict(order, s1, s2, s3)
                val s = (((pred + ures) and 0xFFFF) shl 16) shr 16
                storeSample(out, i, chIndex, nCh, s)
                s3 = s2
                s2 = s1
                s1 = s
                i++
            }
        }
    }

    private fun readResidual(br: BitReader, k: Int): Int {
        if (k == 15) return br.readBits(16)
        var q = 0
        while (q < 15 && br.readBits(1) == 1) q++
        return if (q == 15) {
            checkIntegrity(br.readBits(1) == 0) { "Malformed XREZ Rice escape terminator" }
            br.readBits(16)
        } else {
            val rem = if (k > 0) br.readBits(k) else 0
            (q shl k) or rem
        }
    }

    private fun predict(order: Int, s1: Int, s2: Int, s3: Int): Int = when (order) {
        1 -> s1
        2 -> 2 * s1 - s2
        3 -> 3 * s1 - 3 * s2 + s3
        else -> 0
    }

    private fun storeSample(out: ByteArray, frameIdx: Int, chIdx: Int, nCh: Int, sample: Int) {
        val off = (frameIdx * nCh + chIdx) * 2
        out[off] = sample.toByte()
        out[off + 1] = (sample ushr 8).toByte()
    }

    private class BitReader(private val buf: ByteArray, private var pos: Int, private val limit: Int) {
        private var acc = 0
        private var bits = 0

        fun readBits(n: Int): Int {
            if (n == 0) return 0
            while (bits < n) {
                checkIntegrity(pos < limit) { "Truncated XREZ Rice bitstream" }
                acc = (acc shl 8) or (buf[pos++].toInt() and 0xFF)
                bits += 8
            }
            bits -= n
            return (acc ushr bits) and ((1 shl n) - 1)
        }

        fun finish() {
            checkIntegrity(pos == limit) { "Trailing bytes after XREZ Rice payload" }
            checkIntegrity(bits == 0 || (acc and ((1 shl bits) - 1)) == 0) { "Non-zero XREZ padding bits" }
        }
    }

    private inline fun checkIntegrity(condition: Boolean, message: () -> String) {
        if (!condition) throw XrecException(XrecFailure.INTEGRITY, message())
    }
}
