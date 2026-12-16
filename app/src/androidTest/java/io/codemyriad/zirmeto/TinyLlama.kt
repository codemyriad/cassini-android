@file:Suppress("MagicNumber") // GGUF v3 type tags, tensor sizes and alignment.

package io.codemyriad.zirmeto

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/** A one-layer CPU fixture. The residual is all ones and only the output row for "a" has positive logits. */
internal fun tinyLlama(): ByteArray {
    val width = 64
    val tokens = listOf("<unk>", "<s>", "</s>") + List(256) { "<0x%02X>".format(Locale.ROOT, it) } + listOf("▁", "a")
    val tensors = linkedMapOf(
        "token_embd" to tokens.size,
        "output_norm" to 1,
        "output" to tokens.size,
        "blk.0.attn_q" to width,
        "blk.0.attn_k" to width,
        "blk.0.attn_v" to width,
        "blk.0.attn_output" to width,
        "blk.0.attn_norm" to 1,
        "blk.0.ffn_gate" to width,
        "blk.0.ffn_up" to width,
        "blk.0.ffn_down" to width,
        "blk.0.ffn_norm" to 1,
    )
    val data = ByteBuffer.allocate(512 * 1024).order(ByteOrder.LITTLE_ENDIAN)
    data.put("GGUF".toByteArray()).putInt(3).putLong(tensors.size.toLong()).putLong(13)
    data.metadata(tokens, width)
    var offset = 0L
    for ((name, rows) in tensors) {
        data.text("$name.weight")
        data.putInt(if (rows == 1) 1 else 2).putLong(width.toLong())
        if (rows > 1) data.putLong(rows.toLong())
        data.putInt(0).putLong(offset) // F32, relative to the aligned data section.
        offset += rows * width * Float.SIZE_BYTES
    }
    while (data.position() % 32 != 0) data.put(0)
    for ((name, rows) in tensors) {
        repeat(rows) { row ->
            val one = name == "token_embd" || name == "output_norm" || (name == "output" && row == tokens.lastIndex)
            repeat(width) { data.putFloat(if (one) 1f else 0f) }
        }
    }
    return data.array().copyOf(data.position())
}

private fun ByteBuffer.text(value: String) {
    val bytes = value.toByteArray()
    putLong(bytes.size.toLong()).put(bytes)
}

private fun ByteBuffer.metadata(tokens: List<String>, width: Int) {
    for (key in listOf("general.architecture", "tokenizer.ggml.model")) {
        text(key)
        putInt(8)
        text("llama")
    }
    val dimensions = mapOf(
        "context_length" to 16_384,
        "embedding_length" to width,
        "feed_forward_length" to width,
        "attention.head_count" to 1,
        "attention.head_count_kv" to 1,
        "block_count" to 1,
        "rope.dimension_count" to width,
    )
    for ((key, value) in dimensions) {
        text("llama.$key")
        putInt(4).putInt(value)
    }
    text("llama.attention.layer_norm_rms_epsilon")
    putInt(6).putFloat(1e-5f)
    text("tokenizer.ggml.tokens")
    putInt(9).putInt(8).putLong(tokens.size.toLong())
    tokens.forEach { text(it) }
    text("tokenizer.ggml.scores")
    putInt(9).putInt(6).putLong(tokens.size.toLong())
    tokens.forEach { putFloat(0f) }
    text("tokenizer.ggml.token_type")
    putInt(9).putInt(5).putLong(tokens.size.toLong())
    // Unknown, BOS, EOS, byte fallback, then normal pieces.
    (listOf(2, 3, 3) + List(256) { 6 } + listOf(1, 1)).forEach { putInt(it) }
}
