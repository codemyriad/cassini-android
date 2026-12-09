# libcassini_transcribe (D-1341): a JNI shim over transcribe.cpp 0.6.0 (MIT, bundles ggml 1.1.0, MIT) for Cohere
# Transcribe 2 Nano Q4_K_M. Built for arm64-v8a only, from the pinned source that scripts/fetch-transcribe-source.sh
# unpacks into .tools/transcribe/source. Without that source, or on another ABI, nothing is built and the app reports
# the model as unavailable on the phone (TranscribeNative.available).
if(NOT ANDROID_ABI STREQUAL "arm64-v8a")
  return()
endif()
if(NOT TRANSCRIBE_SOURCE OR NOT EXISTS "${TRANSCRIBE_SOURCE}/include/transcribe.h")
  message(STATUS "transcribe.cpp source not found; libcassini_transcribe is not built")
  return()
endif()
# A portable static CPU build (cassini-ux POC doc, section 2, step 1): no -march=native, no OpenMP (ggml's own pool),
# no GPU backend and no dynamic backend modules, only what the library needs.
set(TRANSCRIBE_BUILD_SHARED OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_METAL OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_VULKAN OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_CUDA OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_HIP OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_INSTALL OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_USE_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
add_subdirectory("${TRANSCRIBE_SOURCE}" transcribe-cpp EXCLUDE_FROM_ALL)
# transcribe.cpp names its public headers from CMAKE_SOURCE_DIR, which is this project's, not its own.
target_include_directories(transcribe PUBLIC "${TRANSCRIBE_SOURCE}/include")

add_library(cassini_transcribe SHARED transcribe-jni.cpp)
target_link_libraries(cassini_transcribe PRIVATE transcribe)
target_compile_features(cassini_transcribe PRIVATE cxx_std_17)
target_compile_options(cassini_transcribe PRIVATE -Wall -Wextra -fvisibility=hidden)
target_link_options(cassini_transcribe PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,--no-undefined" "-Wl,--exclude-libs,ALL")
