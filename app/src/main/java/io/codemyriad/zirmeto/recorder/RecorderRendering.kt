package io.codemyriad.zirmeto.recorder

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withSave
import io.codemyriad.zirmeto.core.recorder.CwxEncoder
import io.codemyriad.zirmeto.core.recorder.CwxTranscript
import io.codemyriad.zirmeto.core.recorder.CwxWord
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.floor

/** Optional CWR1 tail. Layout happens only for an actual upload, never when polling the library. */
@Suppress("MagicNumber") // 150 x 16 at 2x, four 2-bit samples per byte. See firmware CWR1 format.
internal class RecorderRendering {
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        // CWR1 uses only glyph alpha. The default opaque paint supplies full coverage.
        textSize = 28f
    }
    private val bitmap = createBitmap(300, 96)
    private val canvas = Canvas(bitmap)
    private val pixels = IntArray(300 * 96)

    // Avoid a second full-size copy of the compressed rows while building the upload.
    private class Section : ByteArrayOutputStream() {
        fun copyTo(out: ByteBuffer) {
            out.put(buf, 0, size())
        }
    }

    private val records = Section()
    private val index = Section()
    private var lastTime = 0L
    private var wordCount = 0

    private class Token(val word: CwxWord, val start: Int, val end: Int)

    /** Keep working memory bounded even for books. A file over the budget still has its native CWX. */
    fun append(base: ByteArray, transcript: CwxTranscript): ByteArray {
        records.reset()
        index.reset()
        lastTime = 0L
        wordCount = 0
        val words = ByteBuffer.wrap(base).order(ByteOrder.LITTLE_ENDIAN).getInt(12)
        if (!render(transcript, words)) return base
        val out = ByteBuffer.allocate(base.size + records.size() + index.size() + 16).order(ByteOrder.LITTLE_ENDIAN)
        out.put(base)
        records.copyTo(out)
        index.copyTo(out)
        out.put("CWR1".toByteArray()).putInt(base.size).putInt(index.size() / 8).putInt(words)
        return out.array()
    }

    private fun render(transcript: CwxTranscript, words: Int): Boolean {
        var previousSpeaker: Int? = null
        val pending = ArrayList<CwxWord>(12)
        for (word in transcript.words) {
            val text = CwxEncoder.cleanSpacing(word.text)
            if (text.isEmpty()) continue
            if (text.length > 4096 || records.size() > 16 * 1024 * 1024) return false
            val turn = word.turnStart || word.speakerIndex != previousSpeaker
            if (turn || pending.size == 12) {
                flush(pending, transcript.speakers.size, turn)
            }
            pending += word.copy(text = text, turnStart = turn)
            previousSpeaker = word.speakerIndex
            wordCount++
        }
        flush(pending, transcript.speakers.size, true)
        return index.size() > 0 && words == wordCount && records.size() <= 16 * 1024 * 1024
    }

    private fun needsSpace(left: Char, right: Char): Boolean {
        fun compact(c: Char) = c in '一'..'鿿' || c in '、'..'ヿ' || c in "，。！？：；"
        return !(compact(left) && compact(right)) && right !in ",.!?:;،؟)]»，。！？" && left !in "([«"
    }

    /** Carry the unfinished last line into the next batch without breaking a token in two. */
    private fun flush(pending: MutableList<CwxWord>, declared: Int, finish: Boolean) {
        if (pending.isEmpty()) return
        val text = StringBuilder()
        val tokens = pending.map { word ->
            if (text.isNotEmpty() && needsSpace(text.last(), word.text.first())) text.append(' ')
            val start = text.length
            text.append(word.text)
            Token(word, start, text.length)
        }
        val builder = StaticLayout.Builder.obtain(text, 0, text.length, paint, 296)
            .setIncludePad(false)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
        if (Build.VERSION.SDK_INT >= 28) builder.setUseLineSpacingFromFallbacks(true)
        val layout = builder.build()
        val lastStart = layout.getLineStart(layout.lineCount - 1)
        val carry = if (finish) -1 else tokens.indexOfFirst { it.start == lastStart }
        val lines = if (carry > 0) layout.lineCount - 1 else layout.lineCount
        for (line in 0 until lines) {
            writeLine(layout, line, tokens, declared)
        }
        if (carry > 0) pending.subList(0, carry).clear() else pending.clear()
    }

    private fun writeLine(layout: StaticLayout, line: Int, tokens: List<Token>, declared: Int) {
        val start = layout.getLineStart(line)
        val end = layout.getLineVisibleEnd(line)
        val visible = tokens.filter { it.end > start && it.start < end }
        if (visible.isEmpty()) return
        val first = visible.first()
        val speaker = first.word.speakerIndex.takeIf { it in 0 until minOf(declared, 15) } ?: minOf(declared, 15)
        val header = ByteBuffer.allocate(4 + 10 * visible.size).order(ByteOrder.LITTLE_ENDIAN)
        val turn = first.word.turnStart && first.start >= start
        header.put(speaker.toByte()).put(if (turn) 1 else 0).put(visible.size.toByte()).put(0)
        for (token in visible) {
            val from = maxOf(start, token.start)
            val to = minOf(end, token.end)
            val time = maxOf(lastTime, token.time(from))
            if (token === first) {
                val entry = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                index.write(entry.putInt(time.toInt()).putInt(records.size()).array())
            }
            lastTime = time
            val path = Path()
            layout.getSelectionPath(from, to, path)
            val bounds = RectF()
            @Suppress("DEPRECATION")
            path.computeBounds(bounds, true)
            val x = floor(bounds.left / 2 + 1).toInt().coerceIn(0, 148)
            val right = ceil(bounds.right / 2 + 1).toInt().coerceIn(x + 1, 150)
            header.putInt(time.toInt()).putInt(maxOf(time, token.time(to)).toInt())
                .put(x.toByte()).put(right.toByte())
        }
        records.write(header.array())
        pack(raster(layout, line))
    }

    // Long unspaced tokens can span lines. Divide their time between the visible fragments.
    private fun Token.time(offset: Int): Long {
        val begin = word.startMs.coerceAtLeast(0)
        return begin + (word.endMs - begin).coerceAtLeast(0) * (offset - start) / (end - start)
    }

    private fun raster(layout: StaticLayout, line: Int): ByteArray {
        bitmap.eraseColor(Color.TRANSPARENT)
        canvas.withSave {
            val height = layout.getLineBottom(line) - layout.getLineTop(line)
            clipRect(0, 0, 300, height)
            translate(2f, -layout.getLineTop(line).toFloat())
            layout.draw(this)
        }
        bitmap.getPixels(pixels, 0, 300, 0, 0, 300, 96)
        val top = pixels.indexOfFirst { it != 0 }.coerceAtLeast(0) / 300
        val bottom = pixels.indexOfLast { it != 0 }.coerceAtLeast(0) / 300
        // Keep a common baseline where possible, fitting taller scripts to the row.
        val rows = maxOf(32, bottom - top + 1)
        val baseline = layout.getLineBaseline(line) - layout.getLineTop(line)
        val origin = (baseline - 25).coerceIn(bottom + 1 - rows, top)
        val mask = ByteArray(600)
        for (i in 0 until 2400) {
            var alpha = 0
            for (dy in 0..1) {
                val y = origin + (i / 150 * 2 + dy) * rows / 32
                if (y !in 0 until 96) continue
                val p = y * 300 + i % 150 * 2
                alpha += Color.alpha(pixels[p]) + Color.alpha(pixels[p + 1])
            }
            val level = (alpha * 3 + 510) / 1020
            mask[i / 4] = (mask[i / 4].toInt() or (level shl (6 - 2 * (i % 4)))).toByte()
        }
        return mask
    }

    /** High bit means a run of transparent bytes, otherwise literal. Length minus one in the low bits. */
    private fun pack(mask: ByteArray) {
        var i = 0
        while (i < mask.size) {
            val zero = mask[i].toInt() == 0
            var end = i + 1
            while (end < mask.size && end - i < 128 && (mask[end].toInt() == 0) == zero) end++
            records.write((if (zero) 128 else 0) or (end - i - 1))
            if (!zero) records.write(mask, i, end - i)
            i = end
        }
    }
}
