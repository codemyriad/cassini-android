// SPDX-License-Identifier: GPL-3.0-or-later
#include <jni.h>
#include <memory>
#include <string>
#include <vector>
#include "sentencepiece_processor.h"

using Processor = sentencepiece::SentencePieceProcessor;

extern "C" JNIEXPORT jlong JNICALL
Java_io_codemyriad_cassini_engine_search_EmbeddingNative_openTokenizer(JNIEnv *env, jobject, jstring path) {
    auto processor = std::make_unique<Processor>();
    const char *filename = env->GetStringUTFChars(path, nullptr);
    if (!filename) return 0;
    auto status = processor->Load(filename);
    env->ReleaseStringUTFChars(path, filename);
    if (!status.ok()) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), status.ToString().c_str());
        return 0;
    }
    return reinterpret_cast<jlong>(processor.release());
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_io_codemyriad_cassini_engine_search_EmbeddingNative_encode(JNIEnv *env, jobject, jlong handle, jbyteArray utf8) {
    auto processor = reinterpret_cast<Processor *>(handle);
    std::string text(env->GetArrayLength(utf8), '\0');
    env->GetByteArrayRegion(utf8, 0, text.size(), reinterpret_cast<jbyte *>(text.data()));
    if (env->ExceptionCheck()) return nullptr;
    std::vector<int> ids;
    auto status = processor->Encode(text, &ids);
    if (!status.ok()) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), status.ToString().c_str());
        return nullptr;
    }
    std::vector<jlong> longs(ids.begin(), ids.end());
    auto result = env->NewLongArray(longs.size());
    if (result) env->SetLongArrayRegion(result, 0, longs.size(), longs.data());
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_io_codemyriad_cassini_engine_search_EmbeddingNative_closeTokenizer(JNIEnv *, jobject, jlong handle) {
    delete reinterpret_cast<Processor *>(handle);
}
