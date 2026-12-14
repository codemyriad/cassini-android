package io.codemyriad.cassini.core.llm

import org.json.JSONArray
import org.json.JSONObject

/** One chat message. */
data class LlmMessage(val role: String, val content: String) {
    companion object {
        fun system(content: String) = LlmMessage("system", content)
        fun user(content: String) = LlmMessage("user", content)
    }
}

/**
 * One chat completion request. [thinkingBudget] 0 disables reasoning; [responseFormat] is an OpenAI
 * `response_format` object as JSON text; [repeatPenalty] is null except on the repair of a repetition loop.
 */
data class LlmRequest(
    val messages: List<LlmMessage>,
    val maxTokens: Int,
    val temperature: Double = 0.0,
    val thinkingBudget: Int = 0,
    val responseFormat: String? = null,
    val repeatPenalty: Double? = null,
) {
    /**
     * The OpenAI-compatible `/v1/chat/completions` body that llama-server accepts. Reasoning is controlled per request
     * with `reasoning_budget_tokens` and `chat_template_kwargs.enable_thinking` (false when the budget is 0).
     */
    fun toChatCompletionJson(model: String): JSONObject {
        val body = JSONObject()
        body.put("model", model)
        body.put("messages", JSONArray(messages.map { JSONObject().put("role", it.role).put("content", it.content) }))
        body.put("max_tokens", maxTokens)
        body.put("temperature", temperature)
        body.put("reasoning_budget_tokens", thinkingBudget)
        body.put("chat_template_kwargs", JSONObject().put("enable_thinking", thinkingBudget != 0))
        responseFormat?.let { body.put("response_format", JSONObject(it)) }
        repeatPenalty?.let { body.put("repeat_penalty", it) }
        return body
    }
}

/** The model's reply. A [finishReason] of `length` means the output was truncated. */
data class LlmCompletion(
    val content: String,
    val finishReason: String = "stop",
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
) {
    val truncated: Boolean get() = finishReason == FINISH_LENGTH

    companion object {
        const val FINISH_LENGTH = "length"
    }
}

/**
 * A swappable local or remote model runtime. [complete] blocks: call it off the main thread, serialized with ASR and
 * diarization. A runtime that must yield (memory pressure, serious heat, recording start) throws from [complete] and
 * releases its model and KV-cache memory; the harness never retries a thrown request.
 */
interface LlmBackend {
    /** The exact token count of [text], or null when the runtime has no tokenizer endpoint. */
    fun countTokens(text: String): Int? = null

    /**
     * The reasoning budget the runtime actually applies to a request that asks for [requested]; a runtime started
     * with a fixed `--reasoning-budget` overrides it. The harness reserves that many extra output tokens.
     */
    fun effectiveThinkingBudget(requested: Int): Int = requested

    fun complete(request: LlmRequest): LlmCompletion
}

/**
 * llama.cpp runtime settings of a selected tier: context size, KV-cache quantization (`-ctk q8_0 -ctv q8_0`, omitted
 * for the `f16` default), flash attention (`-fa on`) and native reasoning control.
 */
data class LlamaLaunch(
    val ctxSize: Int,
    val kvCache: String,
    val flashAttn: Boolean,
    val thinkingBudget: Int,
) {
    /**
     * llama-server arguments after `-m <model>`. A zero [thinkingBudget] passes `--reasoning off --reasoning-budget 0`;
     * a positive one `--reasoning on --reasoning-budget N --reasoning-format deepseek`.
     */
    fun serverArgs(): List<String> = buildList {
        add("-c")
        add(ctxSize.toString())
        if (!kvCache.equals(KV_F16, ignoreCase = true)) {
            addAll(listOf("-ctk", kvCache, "-ctv", kvCache))
        }
        addAll(listOf("-fa", if (flashAttn) "on" else "off"))
        if (thinkingBudget == 0) {
            addAll(listOf("--reasoning", "off", "--reasoning-budget", "0"))
        } else {
            addAll(
                listOf(
                    "--reasoning",
                    "on",
                    "--reasoning-budget",
                    thinkingBudget.toString(),
                    "--reasoning-format",
                    "deepseek"
                )
            )
        }
    }

    /** Output tokens to request: the visible answer plus the reasoning budget a thinking model spends first. */
    fun effectiveMaxTokens(maxTokens: Int): Int = maxTokens + thinkingBudget.coerceAtLeast(0)

    companion object {
        const val KV_F16 = "f16"
    }
}
