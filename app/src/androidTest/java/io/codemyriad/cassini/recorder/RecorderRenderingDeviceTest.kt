package io.codemyriad.cassini.recorder

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.codemyriad.cassini.core.recorder.CwxEncoder
import io.codemyriad.cassini.core.recorder.CwxSpeaker
import io.codemyriad.cassini.core.recorder.CwxTranscript
import io.codemyriad.cassini.core.recorder.CwxWord
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Exercise the handset's actual fonts and shaping engine. The optional export contains only synthetic text. */
@RunWith(AndroidJUnit4::class)
class RecorderRenderingDeviceTest {
    @Test fun multilingualRowsAndRtlTiming() {
        val tokens = listOf("مرحبا", "بالعالم", "Hello", "世界你好世界你好世界你好世界你好世界你好", "हिन्दी", "한국어", "日本語", "Привет")
        val words = tokens.mapIndexed { i, text -> CwxWord(i * 500L, i * 500L + 450, 0, text, i > 1) }
        val transcript = CwxTranscript("Demo", 4000, listOf(CwxSpeaker("Ada")), words)
        val base = CwxEncoder.encode(transcript)
        val prepared = RecorderRendering().append(base, transcript)
        assertArrayEquals(base, prepared.copyOf(base.size))
        val footer = prepared.size - 16
        assertEquals("CWR1", String(prepared, footer, 4))
        val buffer = ByteBuffer.wrap(prepared).order(ByteOrder.LITTLE_ENDIAN)
        val rows = buffer.getInt(footer + 8)
        assertTrue(rows >= 8)
        val index = footer - 8 * rows
        assertEquals(2, prepared[base.size + 2].toInt())
        assertTrue((prepared[base.size + 12].toInt() and 255) > (prepared[base.size + 22].toInt() and 255))
        var previous = -1
        repeat(rows) { i ->
            val start = base.size + buffer.getInt(index + 8 * i + 4)
            val time = buffer.getInt(index + 8 * i)
            assertTrue(time >= previous)
            assertEquals(time, buffer.getInt(start + 4))
            previous = time
            val end = if (i + 1 == rows) index else base.size + buffer.getInt(index + 8 * i + 12)
            checkMask(prepared, start + 4 + 10 * prepared[start + 2], end)
        }
        if (InstrumentationRegistry.getArguments().getString("exportCwr") == "true") {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            File(context.cacheDir, "multilingual-test.cwx").writeBytes(prepared)
        }
    }

    private fun checkMask(bytes: ByteArray, start: Int, end: Int) {
        var offset = start
        var pixels = 0
        var ink = false
        while (offset < end) {
            val control = bytes[offset++].toInt()
            val length = (control and 127) + 1
            if (control >= 0) {
                repeat(length) {
                    if (bytes[offset++].toInt() != 0) ink = true
                }
            }
            pixels += length * 4
        }
        assertEquals(end, offset)
        assertEquals(150 * 16, pixels)
        assertTrue(ink)
    }
}
