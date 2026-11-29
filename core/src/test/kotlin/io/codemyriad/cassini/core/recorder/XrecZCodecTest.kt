@file:Suppress("MagicNumber") // Codec test vectors cover fixed header bit masks and boundary values.

package io.codemyriad.cassini.core.recorder

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.random.Random

class XrecZCodecTest {
    @Test fun roundTripsConstSilenceAndSamples() {
        val raw = ByteArray(1024)
        val encZero = XrecZTestEncoder.encode(raw, 0, raw.size, pcmChannels = 2)
        assertEquals(XrecZCodec.KIND_CONST, encZero.kindHdr)
        assertEquals(2, encZero.wire.size)
        assertArrayEquals(raw, XrecZCodec.decode(encZero.wire, 0, encZero.wire.size, raw.size, encZero.kindHdr, 0))

        for (i in 0 until raw.size step 2) {
            raw[i] = 0x34
            raw[i + 1] = 0x92.toByte()
        }
        val encConst = XrecZTestEncoder.encode(raw, 0, raw.size, pcmChannels = 1)
        assertEquals(XrecZCodec.KIND_CONST, encConst.kindHdr)
        assertArrayEquals(raw, XrecZCodec.decode(encConst.wire, 0, encConst.wire.size, raw.size, encConst.kindHdr, 0))
    }

    @Test fun roundTripsMonoStereoSpikesAndRawFallback() {
        val mono = ByteArray(1024)
        for (i in 0 until 512) {
            val v = (i * 19 - 4000).toShort()
            mono[i * 2] = v.toByte()
            mono[i * 2 + 1] = (v.toInt() ushr 8).toByte()
        }
        val encMono = XrecZTestEncoder.encode(mono, 0, mono.size, pcmChannels = 1)
        assertTrue(encMono.wire.size < mono.size / 2)
        assertArrayEquals(mono, XrecZCodec.decode(encMono.wire, 0, encMono.wire.size, mono.size, encMono.kindHdr, 0))

        val stereo = ByteArray(1024)
        for (i in 0 until 256) {
            val l = (if (i == 100) -32768 else if (i == 101) 32767 else (i * 11)).toShort()
            val r = (-i * 7).toShort()
            stereo[i * 4] = l.toByte()
            stereo[i * 4 + 1] = (l.toInt() ushr 8).toByte()
            stereo[i * 4 + 2] = r.toByte()
            stereo[i * 4 + 3] = (r.toInt() ushr 8).toByte()
        }
        val encStereo = XrecZTestEncoder.encode(stereo, 0, stereo.size, pcmChannels = 2)
        assertTrue(encStereo.wire.size < stereo.size)
        assertArrayEquals(
            stereo,
            XrecZCodec.decode(encStereo.wire, 0, encStereo.wire.size, stereo.size, encStereo.kindHdr, 0),
        )

        val noise = Random(99).nextBytes(1024)
        val encNoise = XrecZTestEncoder.encode(noise, 0, noise.size, pcmChannels = 1)
        assertEquals(XrecZCodec.KIND_RAW, encNoise.kindHdr)
        assertEquals(1024, encNoise.wire.size)
        assertArrayEquals(
            noise,
            XrecZCodec.decode(encNoise.wire, 0, encNoise.wire.size, noise.size, encNoise.kindHdr, 0),
        )
    }

    @Test fun rejectsCorruptOrMalformedPayloads() {
        val mono = ByteArray(1024) { (it * 3).toByte() }
        val enc = XrecZTestEncoder.encode(mono, 0, mono.size, pcmChannels = 1)
        assertEquals(0, XrecZCodec.decode(ByteArray(0), 0, 0, 0, XrecZCodec.KIND_END, 0).size)

        expectIntegrity { XrecZCodec.decode(enc.wire, 0, enc.wire.size, mono.size, enc.kindHdr, param = 1) }
        expectIntegrity { XrecZCodec.decode(enc.wire, 0, enc.wire.size, mono.size, enc.kindHdr or 0x80, 0) }
        expectIntegrity { XrecZCodec.decode(enc.wire, 0, enc.wire.size, mono.size, enc.kindHdr or 0x10, 0) }
        expectIntegrity { XrecZCodec.decode(enc.wire, 0, enc.wire.size - 1, mono.size, enc.kindHdr, 0) }
        expectIntegrity {
            XrecZCodec.decode(enc.wire + byteArrayOf(0), 0, enc.wire.size + 1, mono.size, enc.kindHdr, 0)
        }
    }

    private fun expectIntegrity(block: () -> Unit) {
        try {
            block()
            fail("Expected XrecException(INTEGRITY)")
        } catch (e: XrecException) {
            assertEquals(XrecFailure.INTEGRITY, e.failure)
        }
    }
}
