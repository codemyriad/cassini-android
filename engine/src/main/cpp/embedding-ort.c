// SPDX-License-Identifier: GPL-3.0-or-later
#include <jni.h>
#include <dlfcn.h>
#include <math.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include "onnxruntime_c_api.h"

typedef struct {
    void *ort_library;
    const OrtApi *api;
    OrtEnv *env;
    OrtSession *session;
    OrtMemoryInfo *memory;
} EmbeddingSession;

static void throw_illegal_state(JNIEnv *env, const char *message) {
    jclass type = (*env)->FindClass(env, "java/lang/IllegalStateException");
    if (type != NULL) {
        (*env)->ThrowNew(env, type, message != NULL ? message : "embedding failed");
    }
}

static int check_ort(JNIEnv *env, const OrtApi *api, OrtStatus *status) {
    if (status == NULL) return 1;
    const char *msg = api->GetErrorMessage(status);
    throw_illegal_state(env, msg);
    api->ReleaseStatus(status);
    return 0;
}

static void free_handle(EmbeddingSession *h) {
    if (h == NULL) return;
    if (h->api != NULL) {
        if (h->memory != NULL) h->api->ReleaseMemoryInfo(h->memory);
        if (h->session != NULL) h->api->ReleaseSession(h->session);
        if (h->env != NULL) h->api->ReleaseEnv(h->env);
    }
    if (h->ort_library != NULL) dlclose(h->ort_library);
    free(h);
}

JNIEXPORT jlong JNICALL
Java_io_codemyriad_cassini_engine_search_EmbeddingNative_openSession(
        JNIEnv *env, jclass clazz, jstring model_path) {
    (void)clazz;
    if (model_path == NULL) {
        throw_illegal_state(env, "Missing embedding model path");
        return 0;
    }
    EmbeddingSession *h = (EmbeddingSession *)calloc(1, sizeof(EmbeddingSession));
    if (h == NULL) {
        throw_illegal_state(env, "Out of memory allocating embedding handle");
        return 0;
    }
    h->ort_library = dlopen("libonnxruntime.so", RTLD_NOW | RTLD_LOCAL);
    if (h->ort_library == NULL) {
        throw_illegal_state(env, dlerror());
        free_handle(h);
        return 0;
    }
    const OrtApiBase *(*get_base)(void) = (const OrtApiBase *(*)(void))dlsym(h->ort_library, "OrtGetApiBase");
    if (get_base == NULL || (h->api = get_base()->GetApi(ORT_API_VERSION)) == NULL) {
        throw_illegal_state(env, "Unavailable ONNX Runtime C API");
        free_handle(h);
        return 0;
    }
    if (!check_ort(env, h->api, h->api->CreateEnv(ORT_LOGGING_LEVEL_ERROR, "cassini-embeddings", &h->env))) {
        free_handle(h);
        return 0;
    }
    if (!check_ort(env, h->api, h->api->DisableTelemetryEvents(h->env))) {
        free_handle(h);
        return 0;
    }
    OrtSessionOptions *options = NULL;
    if (!check_ort(env, h->api, h->api->CreateSessionOptions(&options))) {
        free_handle(h);
        return 0;
    }
    const char *c_path = (*env)->GetStringUTFChars(env, model_path, NULL);
    int ok = 0;
    if (c_path != NULL) {
        ok = check_ort(env, h->api, h->api->SetIntraOpNumThreads(options, 1)) &&
             check_ort(env, h->api, h->api->SetInterOpNumThreads(options, 1)) &&
             check_ort(env, h->api, h->api->CreateSession(h->env, c_path, options, &h->session));
        (*env)->ReleaseStringUTFChars(env, model_path, c_path);
    }
    h->api->ReleaseSessionOptions(options);
    if (!ok) {
        free_handle(h);
        return 0;
    }
    if (!check_ort(env, h->api, h->api->CreateCpuMemoryInfo(OrtArenaAllocator, OrtMemTypeDefault, &h->memory))) {
        free_handle(h);
        return 0;
    }
    return (jlong)(intptr_t)h;
}

JNIEXPORT void JNICALL
Java_io_codemyriad_cassini_engine_search_EmbeddingNative_closeSession(JNIEnv *env, jobject self, jlong session) {
    (void)env;
    (void)self;
    free_handle((EmbeddingSession *)(intptr_t)session);
}

JNIEXPORT jfloatArray JNICALL
Java_io_codemyriad_cassini_engine_search_EmbeddingNative_embed(JNIEnv *env, jobject self, jlong session, jlongArray ids) {
    (void)self;
    EmbeddingSession *h = (EmbeddingSession *)(intptr_t)session;
    jsize count = (*env)->GetArrayLength(env, ids);
    if (!h || count < 1 || count > 512) {
        throw_illegal_state(env, "Expected one sequence of at most 512 tokens");
        return NULL;
    }
    jlong tokens[512], mask[512];
    (*env)->GetLongArrayRegion(env, ids, 0, count, tokens);
    if ((*env)->ExceptionCheck(env)) return NULL;
    for (jsize i = 0; i < count; ++i) mask[i] = 1;
    int64_t shape[] = {1, count}, empty_shape[] = {0, 512};
    float dummy = 0;
    const char *names[] = {"input_ids", "attention_mask", "image_features", "video_features", "audio_features"};
    const char *output_name = "sentence_embedding";
    OrtValue *inputs[5] = {NULL}, *output = NULL;
    OrtTensorTypeAndShapeInfo *info = NULL;
    jfloatArray result = NULL;
    void *data = NULL;
    size_t width = 0;
    ONNXTensorElementDataType type;
#define CHECK(call) if (!check_ort(env, h->api, (call))) goto cleanup
    for (int i = 0; i < 5; ++i) {
        CHECK(h->api->CreateTensorWithDataAsOrtValue(h->memory,
              i == 0 ? (void *)tokens : i == 1 ? (void *)mask : (void *)&dummy,
              i < 2 ? count * sizeof(jlong) : 0, i < 2 ? shape : empty_shape, 2,
              i < 2 ? ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64 : ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT, &inputs[i]));
    }
    CHECK(h->api->Run(h->session, NULL, names, (const OrtValue *const *)inputs, 5, &output_name, 1, &output));
    CHECK(h->api->GetTensorTypeAndShape(output, &info));
    CHECK(h->api->GetTensorShapeElementCount(info, &width));
    CHECK(h->api->GetTensorElementType(info, &type));
    if (width != 768 || type != ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT) {
        throw_illegal_state(env, "Unexpected sentence_embedding output");
        goto cleanup;
    }
    CHECK(h->api->GetTensorMutableData(output, &data));
    result = (*env)->NewFloatArray(env, 768);
    if (result) (*env)->SetFloatArrayRegion(env, result, 0, 768, data);
cleanup:
    if (info) h->api->ReleaseTensorTypeAndShapeInfo(info);
    if (output) h->api->ReleaseValue(output);
    for (int i = 0; i < 5; ++i) if (inputs[i]) h->api->ReleaseValue(inputs[i]);
    return result;
}
