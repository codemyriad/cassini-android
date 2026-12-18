// JNI shim over transcribe.cpp 0.6.0 (MIT) for Cohere Transcribe 2 Nano Q4_K_M (D-1341). It follows the C API call
// sequence of zirmeto-ux docs/COHERE-TRANSCRIBE-2.0-NANO-Q4-POC.md section 2: CPU backend, memory-mapped weights,
// n_threads chosen by the caller (min(4, physical cores)), word timestamps, job style, one run at a time.
// Word texts cross as UTF-8 byte arrays: NewStringUTF takes modified UTF-8 and would refuse supplementary characters.
#include <jni.h>

#include <atomic>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "transcribe.h"

namespace {

struct Handle {
    transcribe_model * model = nullptr;
    transcribe_session * session = nullptr;
    std::atomic<bool> abort{false};
};

// transcribe.h 0.x: at most one transcribe_run in flight per model. Each handle owns its model, and the app holds
// NativeBudget around a job, but a process-wide lock keeps the rule even if two handles ever coexist.
std::mutex g_run;

bool should_abort(void * user_data) {
    return static_cast<Handle *>(user_data)->abort.load(std::memory_order_relaxed);
}

Handle * from(jlong handle) {
    return reinterpret_cast<Handle *>(static_cast<intptr_t>(handle));
}

void put_status(JNIEnv * env, jintArray status, int value) {
    if (status != nullptr && env->GetArrayLength(status) > 0) {
        jint v = value;
        env->SetIntArrayRegion(status, 0, 1, &v);
    }
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_io_codemyriad_zirmeto_engine_cohere_TranscribeNative_nativeLoad(
        JNIEnv * env, jobject, jstring path, jint threads, jintArray status) {
    const char * c_path = env->GetStringUTFChars(path, nullptr);
    if (c_path == nullptr) return 0;
    transcribe_init_backends_default();
    transcribe_model_load_params lp;
    transcribe_model_load_params_init(&lp);
    lp.backend = TRANSCRIBE_BACKEND_CPU;
    lp.no_mmap = false;
    auto * handle = new Handle();
    int st = transcribe_model_load_file(c_path, &lp, &handle->model);
    env->ReleaseStringUTFChars(path, c_path);
    if (st == TRANSCRIBE_OK) {
        transcribe_session_params sp;
        transcribe_session_params_init(&sp);
        sp.n_threads = threads;
        st = transcribe_session_init(handle->model, &sp, &handle->session);
    }
    put_status(env, status, st);
    if (st != TRANSCRIBE_OK) {
        transcribe_session_free(handle->session);
        transcribe_model_free(handle->model);
        delete handle;
        return 0;
    }
    transcribe_set_abort_callback(handle->session, should_abort, handle);
    return static_cast<jlong>(reinterpret_cast<intptr_t>(handle));
}

extern "C" JNIEXPORT jint JNICALL
Java_io_codemyriad_zirmeto_engine_cohere_TranscribeNative_nativeRun(
        JNIEnv * env, jobject, jlong ptr, jfloatArray pcm, jint count, jstring language, jboolean verbatim) {
    Handle * handle = from(ptr);
    if (handle == nullptr || count <= 0 || count > env->GetArrayLength(pcm)) return TRANSCRIBE_ERR_INVALID_ARG;
    std::vector<float> samples(static_cast<size_t>(count));
    env->GetFloatArrayRegion(pcm, 0, count, samples.data());
    std::string lang;
    if (language != nullptr) {
        const char * c_lang = env->GetStringUTFChars(language, nullptr);
        if (c_lang == nullptr) return TRANSCRIBE_ERR_INVALID_ARG;
        lang = c_lang;
        env->ReleaseStringUTFChars(language, c_lang);
    }
    transcribe_run_params rp;
    transcribe_run_params_init(&rp);
    rp.timestamps = TRANSCRIBE_TIMESTAMPS_WORD;
    rp.language = lang.empty() ? nullptr : lang.c_str();
    rp.transcript_style = verbatim ? TRANSCRIBE_TRANSCRIPT_STYLE_VERBATIM : TRANSCRIBE_TRANSCRIPT_STYLE_CLEAN;
    std::lock_guard<std::mutex> lock(g_run);
    return transcribe_run(handle->session, samples.data(), count, &rp);
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_io_codemyriad_zirmeto_engine_cohere_TranscribeNative_nativeWordTexts(JNIEnv * env, jobject, jlong ptr) {
    Handle * handle = from(ptr);
    jclass bytes = env->FindClass("[B");
    int n = handle == nullptr ? 0 : transcribe_n_words(handle->session);
    if (n < 0) n = 0;
    jobjectArray out = env->NewObjectArray(n, bytes, nullptr);
    if (out == nullptr) return nullptr;
    for (int i = 0; i < n; ++i) {
        transcribe_word w;
        transcribe_word_init(&w);
        const char * text = "";
        if (transcribe_get_word(handle->session, i, &w) == TRANSCRIBE_OK && w.text != nullptr) text = w.text;
        auto len = static_cast<jsize>(std::strlen(text));
        jbyteArray row = env->NewByteArray(len);
        if (row == nullptr) return nullptr;
        env->SetByteArrayRegion(row, 0, len, reinterpret_cast<const jbyte *>(text));
        env->SetObjectArrayElement(out, i, row);
        env->DeleteLocalRef(row);
    }
    return out;
}

// Two values per word, t0_ms then t1_ms, from the start of the PCM given to the last run.
extern "C" JNIEXPORT jlongArray JNICALL
Java_io_codemyriad_zirmeto_engine_cohere_TranscribeNative_nativeWordTimes(JNIEnv * env, jobject, jlong ptr) {
    Handle * handle = from(ptr);
    int n = handle == nullptr ? 0 : transcribe_n_words(handle->session);
    if (n < 0) n = 0;
    std::vector<jlong> times(static_cast<size_t>(n) * 2);
    for (int i = 0; i < n; ++i) {
        transcribe_word w;
        transcribe_word_init(&w);
        if (transcribe_get_word(handle->session, i, &w) == TRANSCRIBE_OK) {
            times[2 * i] = w.t0_ms;
            times[2 * i + 1] = w.t1_ms;
        }
    }
    jlongArray out = env->NewLongArray(static_cast<jsize>(times.size()));
    if (out != nullptr) env->SetLongArrayRegion(out, 0, static_cast<jsize>(times.size()), times.data());
    return out;
}

extern "C" JNIEXPORT void JNICALL
Java_io_codemyriad_zirmeto_engine_cohere_TranscribeNative_nativeAbort(JNIEnv *, jobject, jlong ptr) {
    Handle * handle = from(ptr);
    if (handle != nullptr) handle->abort.store(true, std::memory_order_relaxed);
}

extern "C" JNIEXPORT void JNICALL
Java_io_codemyriad_zirmeto_engine_cohere_TranscribeNative_nativeFree(JNIEnv *, jobject, jlong ptr) {
    Handle * handle = from(ptr);
    if (handle == nullptr) return;
    transcribe_session_free(handle->session);
    transcribe_model_free(handle->model);
    delete handle;
}

extern "C" JNIEXPORT jstring JNICALL
Java_io_codemyriad_zirmeto_engine_cohere_TranscribeNative_nativeStatusString(JNIEnv * env, jobject, jint status) {
    const char * text = transcribe_status_string(status);
    return env->NewStringUTF(text == nullptr ? "" : text);
}

extern "C" JNIEXPORT jstring JNICALL
Java_io_codemyriad_zirmeto_engine_cohere_TranscribeNative_nativeVersion(JNIEnv * env, jobject) {
    const char * text = transcribe_version();
    return env->NewStringUTF(text == nullptr ? "" : text);
}
