#include <nlohmann/json.hpp>
#include "chat.h"
#include "common.h"
#include "reasoning-budget.h"
#include "llama-cpp.h"
#include <jni.h>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <mutex>
#include <stdexcept>

namespace {
struct Session {
    std::atomic<bool> stopped{false};
    std::mutex gate;
    std::condition_variable changed;
    bool decoding = false;
    llama_model_ptr model;
    common_chat_templates_ptr templates;
    llama_context_ptr ctx;

    void check() const {
        if (stopped.load()) throw std::runtime_error("cancelled");
    }
};

bool aborted(void *data) { return static_cast<Session *>(data)->stopped.load(); }
bool loading(float, void *data) { return !aborted(data); }

std::string bytes(JNIEnv *env, jbyteArray input) {
    std::string result(env->GetArrayLength(input), 0);
    env->GetByteArrayRegion(input, 0, result.size(), reinterpret_cast<jbyte *>(result.data()));
    return result;
}

void failure(JNIEnv *env) {
    if (!env->ExceptionCheck()) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "Local inference failed");
    }
}

ggml_type cache(const std::string &name) {
    if (name == "q4_0") return GGML_TYPE_Q4_0;
    if (name == "q8_0") return GGML_TYPE_Q8_0;
    if (name == "f16") return GGML_TYPE_F16;
    throw std::invalid_argument("KV type");
}

void decode(Session &s, llama_token *tokens, int count) {
    s.check();
    if (llama_decode(s.ctx.get(), llama_batch_get_one(tokens, count)) != 0) {
        throw std::runtime_error("decode");
    }
}

std::string generate(Session &s, const nlohmann::json &request) {
    s.check();
    common_chat_templates_inputs input;
    input.enable_thinking = false;
    input.chat_template_kwargs["enable_thinking"] = "false";
    for (const auto &message : request.at("messages")) {
        common_chat_msg msg;
        msg.role = message.at("role").get<std::string>();
        msg.content = message.at("content").get<std::string>();
        input.messages.push_back(std::move(msg));
    }
    if (request.contains("response_format")) {
        input.json_schema = request.at("response_format").at("json_schema").at("schema").dump();
    }
    auto chat = common_chat_templates_apply(s.templates.get(), input);
    auto ctx = s.ctx.get();
    auto vocab = llama_model_get_vocab(s.model.get());
    llama_memory_clear(llama_get_memory(ctx), true);
    std::vector<llama_token> prompt;
    for (const auto &part : chat.prompt.parts) {
        auto tokens = common_tokenize(vocab, part.text, prompt.empty(), !(part.mark & COMMON_CHAT_MARK_INPUT));
        prompt.insert(prompt.end(), tokens.begin(), tokens.end());
    }
    const int limit = request.at("max_tokens");
    if (prompt.empty() || prompt.size() + limit > llama_n_ctx(ctx)) throw std::runtime_error("context");
    for (size_t offset = 0; offset < prompt.size(); offset += llama_n_batch(ctx)) {
        decode(s, prompt.data() + offset, std::min<size_t>(llama_n_batch(ctx), prompt.size() - offset));
    }
    llama_sampler_ptr chain(llama_sampler_chain_init(llama_sampler_chain_default_params()));
    // Mirror llama-server's zero reasoning budget as well as disabling thinking in Jinja.
    if (!chat.thinking_start_tag.empty() && !chat.thinking_end_tags.empty()) {
        auto start = common_tokenize(vocab, chat.thinking_start_tag, false, true);
        std::vector<llama_tokens> ends;
        for (const auto &tag : chat.thinking_end_tags) {
            if (!tag.empty()) ends.push_back(common_tokenize(vocab, tag, false, true));
        }
        if (!ends.empty()) {
            auto budget = common_reasoning_budget_init(vocab, {start}, ends, ends.front(), 0);
            for (auto token : common_tokenize(vocab, chat.generation_prompt, false, true)) {
                llama_sampler_accept(budget, token);
            }
            llama_sampler_chain_add(chain.get(), budget);
        }
    }
    if (!chat.grammar.empty()) {
        auto grammar = llama_sampler_init_grammar(vocab, chat.grammar.c_str(), "root");
        if (!grammar) throw std::runtime_error("grammar");
        llama_sampler_chain_add(chain.get(), grammar);
    }
    if (request.contains("repeat_penalty")) {
        llama_sampler_chain_add(chain.get(), llama_sampler_init_penalties(
            llama_vocab_n_tokens(vocab), 64, request.at("repeat_penalty").get<float>(), 0, 0));
    }
    llama_sampler_chain_add(chain.get(), llama_sampler_init_greedy());
    std::string answer;
    int count = 0;
    for (; count < limit; ++count) {
        s.check();
        auto token = llama_sampler_sample(chain.get(), ctx, -1);
        if (llama_vocab_is_eog(vocab, token)) break;
        answer += common_token_to_piece(vocab, token, false);
        if (count + 1 < limit) decode(s, &token, 1);
    }
    nlohmann::json reply = {{"content", answer}, {"length", count == limit},
                             {"prompt", prompt.size()}, {"tokens", count}};
    return reply.dump(-1, ' ', false, nlohmann::json::error_handler_t::replace);
}
} // namespace

#define JNI_EXPORT extern "C" JNIEXPORT
#define METHOD(name) JNICALL Java_io_codemyriad_zirmeto_engine_llm_LlamaNative_##name

JNI_EXPORT jlong METHOD(create)(JNIEnv *env, jobject) try {
    static std::once_flag init;
    std::call_once(init, [] {
        llama_log_set([](ggml_log_level, const char *, void *) {}, nullptr);
        llama_backend_init();
    });
    return reinterpret_cast<jlong>(new Session());
} catch (...) { failure(env); return 0; }

JNI_EXPORT void METHOD(load)(JNIEnv *env, jobject, jlong handle, jbyteArray path, jint size,
                             jbyteArray kv, jboolean flash) try {
    auto &s = *reinterpret_cast<Session *>(handle);
    s.check();
    auto params = llama_model_default_params();
    params.n_gpu_layers = 0;
    params.progress_callback = loading;
    params.progress_callback_user_data = &s;
    s.model.reset(llama_model_load_from_file(bytes(env, path).c_str(), params));
    if (!s.model) throw std::runtime_error("model");
    s.check();
    s.templates = common_chat_templates_init(s.model.get(), "");
    auto cp = llama_context_default_params();
    cp.n_ctx = size;
    cp.swa_full = false;
    cp.n_batch = cp.n_ubatch = 256;
    cp.n_threads = cp.n_threads_batch = 4;
    cp.type_k = cp.type_v = cache(bytes(env, kv));
    cp.flash_attn_type = flash ? LLAMA_FLASH_ATTN_TYPE_ENABLED : LLAMA_FLASH_ATTN_TYPE_DISABLED;
    cp.abort_callback = aborted;
    cp.abort_callback_data = &s;
    s.ctx.reset(llama_init_from_model(s.model.get(), cp));
    if (!s.templates || !s.ctx) throw std::runtime_error("context");
} catch (...) { failure(env); }

JNI_EXPORT jint METHOD(count)(JNIEnv *env, jobject, jlong handle, jbyteArray text) try {
    auto &s = *reinterpret_cast<Session *>(handle);
    s.check();
    return common_tokenize(s.ctx.get(), bytes(env, text), false).size();
} catch (...) { failure(env); return 0; }

JNI_EXPORT jbyteArray METHOD(complete)(JNIEnv *env, jobject, jlong handle, jbyteArray body) try {
    auto reply = generate(*reinterpret_cast<Session *>(handle), nlohmann::json::parse(bytes(env, body)));
    auto data = env->NewByteArray(reply.size());
    if (data) env->SetByteArrayRegion(data, 0, reply.size(), reinterpret_cast<const jbyte *>(reply.data()));
    return data;
} catch (...) { failure(env); return nullptr; }

// Device test only. Install after load so neither model progress nor context setup can signal the gate.
JNI_EXPORT void METHOD(pauseDecode)(JNIEnv *, jobject, jlong handle) {
    auto &s = *reinterpret_cast<Session *>(handle);
    llama_set_abort_callback(s.ctx.get(), [](void *data) {
        auto &session = *static_cast<Session *>(data);
        std::unique_lock lock(session.gate);
        session.decoding = true;
        session.changed.notify_all();
        session.changed.wait(lock, [&] { return session.stopped.load(); });
        return aborted(data);
    }, &s);
}

JNI_EXPORT jboolean METHOD(awaitDecode)(JNIEnv *, jobject, jlong handle) {
    auto &s = *reinterpret_cast<Session *>(handle);
    std::unique_lock lock(s.gate);
    return s.changed.wait_for(lock, std::chrono::seconds(30), [&] { return s.decoding; });
}

JNI_EXPORT void METHOD(stop)(JNIEnv *, jobject, jlong handle) {
    auto &s = *reinterpret_cast<Session *>(handle);
    std::lock_guard lock(s.gate);
    s.stopped.store(true);
    s.changed.notify_all();
}

JNI_EXPORT void METHOD(release)(JNIEnv *, jobject, jlong handle) {
    delete reinterpret_cast<Session *>(handle);
}
