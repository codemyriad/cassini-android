package io.codemyriad.cassini.recorder

import io.codemyriad.cassini.core.recorder.CwxEncoder
import io.codemyriad.cassini.core.recorder.CwxReader
import io.codemyriad.cassini.core.recorder.CwxSpeaker
import io.codemyriad.cassini.core.recorder.CwxTranscript
import io.codemyriad.cassini.core.recorder.CwxWord
import io.codemyriad.cassini.core.recorder.FakeRecorder
import io.codemyriad.cassini.core.recorder.XrecAuth
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecorderRenderingTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun firmwareUpgradeAddsRenderingOnceAndLeavesTheOriginalTranscriptReadable() = runBlocking {
        val key = ByteArray(XrecAuth.KEY_BYTES) { it.toByte() }
        val radio = FakeRadio(FakeRecorder(key = key.copyOf()))
        val library = FakeLibrary()
        radio.device.files["REC_0001.wav"] = recording(10_000)
        val (sync, store) = recorderSync(folder.root, radio, library)
        try {
            store.bound(key)
            sync.sync()
            val words = listOf(CwxWord(0, 400, 0, "Hello"), CwxWord(500, 900, 0, "there"))
            library.ready["note-1"] = RecorderTranscript("v1", CwxTranscript("Demo", 2000, listOf(CwxSpeaker("Ada")), words))
            assertEquals(1, (sync.sync() as SyncOutcome.Done).uploaded)
            val original = radio.device.files.getValue("REC_0001.cwx")
            radio.device.renderingSupported = true
            assertEquals(1, (sync.sync() as SyncOutcome.Done).uploaded)
            val prepared = radio.device.files.getValue("REC_0001.cwx")
            assertArrayEquals(original, prepared.copyOf(original.size))
            assertEquals("CWR1", String(prepared, prepared.size - 16, 4))
            assertEquals(listOf("Hello", "there"), CwxReader(prepared).wordsFrom(0).map { it.text })
            assertTrue(sync.pendingUploads().isEmpty())
            assertEquals(0, (sync.sync() as SyncOutcome.Done).uploaded)
            radio.device.renderingSupported = false
            assertEquals(1, (sync.sync() as SyncOutcome.Done).uploaded)
            assertArrayEquals(original, radio.device.files.getValue("REC_0001.cwx"))
            assertTrue(sync.pendingUploads().isEmpty())
        } finally {
            radio.device.close()
        }
    }

    @Test fun whitespaceOnlyTokensAreSkippedByBothEncoders() {
        val clean = CwxTranscript("Demo", 1000, listOf(CwxSpeaker("Ada")), listOf(CwxWord(500, 900, 0, "中文")))
        val renderer = RecorderRendering()
        val base = CwxEncoder.encode(clean)
        val expected = renderer.append(base, clean)
        assertTrue(expected.size > base.size)
        for (space in listOf("\u00A0", "\u3000", "\u2002\u202F", "\u0085", "\u0001\t\n")) {
            val padded = clean.copy(words = listOf(CwxWord(0, 400, 0, space)) + clean.words)
            assertArrayEquals(base, CwxEncoder.encode(padded))
            assertArrayEquals("U+${space.first().code.toString(16)}", expected, renderer.append(base, padded))
        }
    }

    @Test fun wrappingAcrossBatchesKeepsEveryTokenOnce() {
        val words = List(85) { i -> CwxWord(i * 500L, i * 500L + 450, 0, "test") }
        val transcript = CwxTranscript("Demo", 43000, listOf(CwxSpeaker("Ada")), words)
        val base = CwxEncoder.encode(transcript)
        val renderer = RecorderRendering()
        val bytes = renderer.append(base, transcript)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val count = buffer.getInt(bytes.size - 8)
        val index = bytes.size - 16 - 8 * count
        val starts = (0 until count).flatMap { row ->
            val start = base.size + buffer.getInt(index + row * 8 + 4)
            val spans = bytes[start + 2].toInt()
            (0 until spans).map { buffer.getInt(start + 4 + 10 * it).toLong() }
        }
        assertEquals(words.map { it.startMs }, starts)
        assertArrayEquals(bytes, renderer.append(base, transcript))
        val empty = transcript.copy(words = emptyList())
        val plain = CwxEncoder.encode(empty)
        assertArrayEquals(plain, renderer.append(plain, empty))
    }

    @Test fun preparedMultilingualRows() {
        val words = listOf("مرحبا", "بالعالم", "Hello", "世界你好世界你好世界你好世界你好世界你好", "हिन्दी", "한국어", "日本語", "Привет")
            .mapIndexed { i, text -> CwxWord(i * 500L, i * 500L + 450, 0, text, i > 1) }
        val transcript = CwxTranscript("Demo", 4000, listOf(CwxSpeaker("Ada")), words)
        val base = CwxEncoder.encode(transcript)
        val bytes = RecorderRendering().append(base, transcript)
        assertArrayEquals(base, bytes.copyOf(base.size))
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val footer = bytes.size - 16
        assertEquals("CWR1", String(bytes, footer, 4))
        assertEquals(base.size, buffer.getInt(footer + 4))
        val count = buffer.getInt(footer + 8)
        assertTrue(count >= 8)
        val index = footer - 8 * count
        repeat(count) { i ->
            val start = base.size + buffer.getInt(index + i * 8 + 4)
            val end = if (i + 1 == count) index else base.size + buffer.getInt(index + i * 8 + 12)
            val n = bytes[start + 2].toInt()
            if (i == 0) {
                assertEquals(2, n)
                assertTrue((bytes[start + 12].toInt() and 255) > (bytes[start + 22].toInt() and 255))
            }
            var p = start + 4 + 10 * n
            var size = 0
            var ink = 0
            while (p < end) {
                val control = bytes[p++].toInt()
                val run = (control and 127) + 1
                size += run
                if (control >= 0) {
                    p += run
                    ink += run
                }
            }
            assertEquals(end, p)
            assertEquals(600, size)
            assertTrue(ink > 0)
        }
    }
}
