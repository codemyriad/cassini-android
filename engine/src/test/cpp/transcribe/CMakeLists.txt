cmake_minimum_required(VERSION 3.22)
project(cohere_kernel_test LANGUAGES C CXX)

# Standalone NDK test. Share the actual Android build without packaging a test executable.
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
if(NOT ZIRMETO_COHERE_REFERENCE)
  set(ZI_KERNEL_TESTS ON CACHE BOOL "" FORCE)
endif()
add_subdirectory(../../../main/cpp/transcribe transcribe)
if(ZIRMETO_COHERE_REFERENCE)
  # For paired handset benchmarks only. Give a second copy of the exact JNI
  # wrapper distinct symbols so the two engines can run in the same process.
  set(main "${CMAKE_CURRENT_SOURCE_DIR}/../../../main")
  function(reference_copy input output)
    set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${input}")
    file(READ "${input}" contents)
    string(REPLACE "TranscribeNative" "ReferenceNative" contents "${contents}")
    string(REPLACE "zirmeto_transcribe" "zirmeto_transcribe_reference" contents "${contents}")
    file(WRITE "${CMAKE_BINARY_DIR}/${output}" "${contents}")
  endfunction()
  reference_copy("${main}/cpp/transcribe/transcribe-jni.cpp" reference.cpp)
  reference_copy("${main}/kotlin/io/codemyriad/zirmeto/engine/cohere/TranscribeNative.kt" src/ReferenceNative.kt)
  set_target_properties(zirmeto_transcribe PROPERTIES
    SOURCES "${CMAKE_BINARY_DIR}/reference.cpp"
    OUTPUT_NAME zirmeto_transcribe_reference
    LIBRARY_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/jni/${ANDROID_ABI}")
else()
  # Exercise backend discovery and the C ABI without model weights or an Android system image.
  get_target_property(inference_dir Zirmeto::Inference SOURCE_DIR)
  add_executable(check-cohere-api "${inference_dir}/smoke.c")
  target_link_libraries(check-cohere-api PRIVATE Zirmeto::Inference)
  target_link_options(check-cohere-api PRIVATE -static)
endif()
