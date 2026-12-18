# libzirmeto_transcribe (D-1341): a JNI shim over transcribe.cpp 0.6.0 (MIT, bundles ggml 1.1.0, MIT) for Cohere
# Transcribe 2 Nano Q4_K_M. Built for arm64-v8a only, from the pinned source that scripts/fetch-transcribe-source.sh
# unpacks into .tools/transcribe/source. Without that source, or on another ABI, nothing is built and the app reports
# the model as unavailable on the phone (TranscribeNative.available).
if(NOT ANDROID_ABI STREQUAL "arm64-v8a")
  return()
endif()
if(NOT TRANSCRIBE_SOURCE OR NOT EXISTS "${TRANSCRIBE_SOURCE}/include/transcribe.h")
  message(STATUS "transcribe.cpp source not found; libzirmeto_transcribe is not built")
  return()
endif()
# The two apps build the same C11 session API and CPU optimizations. Keep
# JNI and the Android packaging rules here, outside the private static library.
set(ZI_TRANSCRIBE_SOURCE "${TRANSCRIBE_SOURCE}" CACHE PATH "" FORCE)
set(ZI_PORTABLE_REFERENCE "${ZIRMETO_COHERE_REFERENCE}" CACHE BOOL "" FORCE)
add_subdirectory("${CMAKE_CURRENT_SOURCE_DIR}/../../../../../third_party/zirmeto-inference" inference)

add_library(zirmeto_transcribe SHARED transcribe-jni.cpp)
target_link_libraries(zirmeto_transcribe PRIVATE Zirmeto::Inference)
target_compile_features(zirmeto_transcribe PRIVATE cxx_std_17)
target_compile_options(zirmeto_transcribe PRIVATE -Wall -Wextra -fvisibility=hidden)
target_link_options(zirmeto_transcribe PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,--no-undefined" "-Wl,--exclude-libs,ALL")
