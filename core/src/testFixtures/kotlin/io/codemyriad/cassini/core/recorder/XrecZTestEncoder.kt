// Test encoder and WAV PCM range parser mirroring open_fw/src/xrec_z.c and xrec_proto.c.
@file:Suppress(
    "MagicNumber",
    "ReturnCount",
    "LoopWithTooManyJumpStatements",
    "NestedBlockDepth",
    "LongParameterList",
    "CyclomaticComplexMethod",
    "TooManyFunctions",
)

package io.codemyriad.cassini.core.recorder

import java.io.ByteArrayOutputStream

/** Test-only XREZ v1 encoder matching firmware `src/xrec_z.c` for [FakeRecorder] and codec tests. */
object XrecZTestEncoder {
    private const val PART_SAMPLES = 128

    data class EncodedBlock(val wire: ByteArray, val kindHdr: Int, val param: Int = 0)
    data class WavPcmBounds(val channels: Int, val pcmStart: Int, val pcmEnd: Int)

    fun encode(raw: ByteArray, offset: Int, length: Int, pcmChannels: Int): EncodedBlock {
        require(length in 1..XrecLimits.GETZ_MAX_BLOCK && offset >= 0 && offset + length <= raw.size)
        if (pcmChannels !in 1..2 || length < 2 || length % (2 * pcmChannels) != 0) {
            return EncodedBlock(raw.copyOfRange(offset, offset + length), XrecZCodec.KIND_RAW)
        }
        val first = le16(raw, offset)
        val nS16 = length / 2
        if (length > 2 && (1 until nS16).all { le16(raw, offset + it * 2) == first }) {
            return EncodedBlock(byteArrayOf(first.toByte(), (first ushr 8).toByte()), XrecZCodec.KIND_CONST)
        }
        val nFrames = length / (2 * pcmChannels)
        if (nFrames < 4) {
            return EncodedBlock(raw.copyOfRange(offset, offset + length), XrecZCodec.KIND_RAW)
        }
        return encodeRice(raw, offset, length, nFrames, pcmChannels)
    }

    private fun encodeRice(raw: ByteArray, offset: Int, length: Int, nFrames: Int, pcmChannels: Int): EncodedBlock {
        val order = pickBestOrder(raw, offset, nFrames, pcmChannels)
        val zzPerCh = Array(pcmChannels) { IntArray(nFrames - order) }
        val kPerCh = Array(pcmChannels) { mutableListOf<Int>() }
        var totalBits = pcmChannels * order * 16

        for (c in 0 until pcmChannels) {
            fillChannelResiduals(raw, offset, nFrames, c, pcmChannels, order, zzPerCh[c])
            val nRes = nFrames - order
            var pOff = 0
            while (pOff < nRes) {
                val pLen = minOf(PART_SAMPLES, nRes - pOff)
                val (k, pBits) = pickBestK(zzPerCh[c], pOff, pLen)
                kPerCh[c] += k
                totalBits += pBits
                pOff += pLen
            }
        }

        val wireBytes = (totalBits + 7) ushr 3
        if (wireBytes >= length) {
            return EncodedBlock(raw.copyOfRange(offset, offset + length), XrecZCodec.KIND_RAW)
        }
        val bw = BitWriter()
        for (c in 0 until pcmChannels) {
            for (i in 0 until order) bw.write(16, loadSample(raw, offset, i, c, pcmChannels) and 0xFFFF)
            writeChannelPartitions(bw, zzPerCh[c], kPerCh[c], nFrames - order)
        }
        val kindHdr = XrecZCodec.KIND_RICE or ((pcmChannels - 1) shl 3) or (order shl 5)
        return EncodedBlock(bw.finish(), kindHdr)
    }

    private fun fillChannelResiduals(
        raw: ByteArray,
        offset: Int,
        nFrames: Int,
        ch: Int,
        nCh: Int,
        order: Int,
        outZz: IntArray,
    ) {
        var s1 = 0
        var s2 = 0
        var s3 = 0
        for (i in 0 until nFrames) {
            val s = loadSample(raw, offset, i, ch, nCh)
            if (i >= order) {
                val pred = predict(order, s1, s2, s3)
                outZz[i - order] = zigzag16((s - pred) and 0xFFFF)
            }
            s3 = s2
            s2 = s1
            s1 = s
        }
    }

    private fun writeChannelPartitions(bw: BitWriter, zz: IntArray, ks: List<Int>, nRes: Int) {
        var pOff = 0
        var pIdx = 0
        while (pOff < nRes) {
            val pLen = minOf(PART_SAMPLES, nRes - pOff)
            val k = ks[pIdx++]
            bw.write(4, k)
            if (k == 15) {
                for (j in 0 until pLen) bw.write(16, zz[pOff + j])
            } else {
                val mask = if (k > 0) (1 shl k) - 1 else 0
                for (j in 0 until pLen) writeRiceValue(bw, zz[pOff + j], k, mask)
            }
            pOff += pLen
        }
    }

    private fun writeRiceValue(bw: BitWriter, v: Int, k: Int, mask: Int) {
        val q = v ushr k
        if (q < 15) {
            val unary = if (q > 0) ((1 shl q) - 1) shl 1 else 0
            bw.write(q + 1, unary)
            bw.write(k, v and mask)
        } else {
            bw.write(16, 0xFFFE)
            bw.write(16, v)
        }
    }

    fun packFrame(
        reqId: Int,
        offset: Long,
        rawLen: Int,
        wire: ByteArray,
        kindHdr: Int,
        param: Int,
        pcmCrc: Int,
    ): ByteArray {
        val frame = ByteArray(XrecLimits.GETZ_FRAME_HEADER + wire.size)
        "XREZ".toByteArray(Charsets.US_ASCII).copyInto(frame)
        frame[6] = reqId.toByte()
        frame[7] = (reqId ushr 8).toByte()
        for (i in 0 until 4) frame[8 + i] = (offset ushr (8 * i)).toByte()
        frame[12] = rawLen.toByte()
        frame[13] = (rawLen ushr 8).toByte()
        frame[14] = wire.size.toByte()
        frame[15] = (wire.size ushr 8).toByte()
        frame[16] = kindHdr.toByte()
        frame[17] = param.toByte()
        frame[18] = pcmCrc.toByte()
        frame[19] = (pcmCrc ushr 8).toByte()
        wire.copyInto(frame, XrecLimits.GETZ_FRAME_HEADER)
        val wireCrc = Crc16CcittFalse.compute(frame, 6, 14 + wire.size)
        frame[4] = wireCrc.toByte()
        frame[5] = (wireCrc ushr 8).toByte()
        return frame
    }

    fun parseWavPcmBounds(data: ByteArray, isLive: Boolean): WavPcmBounds? {
        if (!hasRiffWaveHeader(data)) return null
        val scanLimit = minOf(data.size, 512)
        var pos = 12
        var ch = 0
        while (pos + 8 <= scanLimit) {
            val csz = le32(data, pos + 4)
            val id = String(data, pos, 4, Charsets.US_ASCII)
            if (id == "fmt ") {
                ch = parsePcm16Channels(data, pos, csz, scanLimit) ?: return null
            } else if (id == "data") {
                if (ch == 0) return null
                return computeDataBounds(pos + 8, csz, data.size, isLive, ch)
            }
            val adv = 8L + csz + (csz and 1L)
            if (pos + adv > scanLimit) return null
            pos += adv.toInt()
        }
        return null
    }

    private fun hasRiffWaveHeader(data: ByteArray): Boolean =
        data.size >= 44 &&
            String(data, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(data, 8, 4, Charsets.US_ASCII) == "WAVE"

    private fun parsePcm16Channels(data: ByteArray, pos: Int, csz: Long, scanLimit: Int): Int? {
        if (csz < 16 || pos + 8 + 16 > scanLimit) return null
        val tag = le16(data, pos + 8)
        val fch = le16(data, pos + 10)
        val ba = le16(data, pos + 20)
        val bps = le16(data, pos + 22)
        val valid = tag == 1 && (fch == 1 || fch == 2) && bps == 16 && ba == 2 * fch
        return if (valid) fch else null
    }

    private fun computeDataBounds(dstart: Int, csz: Long, fileSize: Int, isLive: Boolean, ch: Int): WavPcmBounds? {
        if (dstart >= fileSize) return null
        var dend = if (isLive) fileSize else minOf(fileSize.toLong(), dstart.toLong() + csz).toInt()
        val fb = 2 * ch
        dend = dstart + ((dend - dstart) / fb) * fb
        return if (dend > dstart) WavPcmBounds(ch, dstart, dend) else null
    }

    private fun pickBestOrder(raw: ByteArray, offset: Int, nFrames: Int, ch: Int): Int {
        val sum = LongArray(4)
        for (c in 0 until ch) {
            var s1 = 0
            var s2 = 0
            var s3 = 0
            for (i in 0 until nFrames) {
                val s = loadSample(raw, offset, i, c, ch)
                for (ord in 0..3) {
                    if (i >= ord) {
                        val ures = (s - predict(ord, s1, s2, s3)) and 0xFFFF
                        sum[ord] += zigzag16(ures).toLong()
                    }
                }
                s3 = s2
                s2 = s1
                s1 = s
            }
        }
        var bestOrd = 0
        var bestCost = Long.MAX_VALUE
        for (ord in 0..3) {
            if (nFrames <= ord) break
            val resN = (nFrames - ord) * ch
            val avg = (sum[ord] / resN).toInt()
            val est = ord * ch * 16L + resN.toLong() * (2 + ilog2(avg + 1))
            if (est < bestCost) {
                bestCost = est
                bestOrd = ord
            }
        }
        return bestOrd
    }

    private fun pickBestK(zz: IntArray, off: Int, n: Int): Pair<Int, Int> {
        var sum = 0L
        for (i in 0 until n) sum += zz[off + i]
        val mean = (sum / n).toInt()
        val est = (mean * 11) ushr 4
        val k0 = minOf(14, ilog2(maxOf(1, est)))
        var bestK = 15
        var bestBits = 4 + 16 * n
        val kLo = maxOf(0, k0 - 2)
        val kHi = minOf(14, k0 + 2)
        if (kLo > 0) {
            val c0 = partCost(zz, off, n, 0)
            if (c0 < bestBits) {
                bestBits = c0
                bestK = 0
            }
        }
        for (k in kLo..kHi) {
            val c = partCost(zz, off, n, k)
            if (c < bestBits) {
                bestBits = c
                bestK = k
            }
        }
        return bestK to bestBits
    }

    private fun partCost(zz: IntArray, off: Int, n: Int, k: Int): Int {
        var bits = 4
        for (i in 0 until n) {
            val q = zz[off + i] ushr k
            bits += if (q < 15) q + 1 + k else 32
        }
        return bits
    }

    private fun predict(order: Int, s1: Int, s2: Int, s3: Int): Int = when (order) {
        1 -> s1
        2 -> 2 * s1 - s2
        3 -> 3 * s1 - 3 * s2 + s3
        else -> 0
    }

    private fun zigzag16(ures: Int): Int = ((ures shl 1) xor (if ((ures and 0x8000) != 0) 0xFFFF else 0)) and 0xFFFF

    private fun le16(b: ByteArray, at: Int): Int = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun le32(b: ByteArray, at: Int): Long =
        le16(b, at).toLong() or (le16(b, at + 2).toLong() shl 16)

    private fun loadSample(raw: ByteArray, offset: Int, frameIdx: Int, chIdx: Int, nCh: Int): Int {
        val u = le16(raw, offset + (frameIdx * nCh + chIdx) * 2)
        return (u shl 16) shr 16
    }

    private fun ilog2(v: Int): Int {
        var x = v
        var b = 0
        while (x > 1) {
            x = x ushr 1
            b++
        }
        return b
    }

    private class BitWriter {
        private val out = ByteArrayOutputStream()
        private var acc = 0
        private var bits = 0

        fun write(nBits: Int, value: Int) {
            if (nBits == 0) return
            acc = (acc shl nBits) or (value and ((1 shl nBits) - 1))
            bits += nBits
            while (bits >= 8) {
                bits -= 8
                out.write((acc ushr bits) and 0xFF)
            }
        }

        fun finish(): ByteArray {
            if (bits > 0) {
                out.write((acc shl (8 - bits)) and 0xFF)
                bits = 0
            }
            return out.toByteArray()
        }
    }
}
