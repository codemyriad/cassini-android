# Applied to every app that depends on :engine (consumerProguardFiles). The rules keep members, not only
# class names: native code reads fields and calls methods by name.
# sherpa-onnx's JNI code reads Kotlin config fields and calls methods by name.
-keep class com.k2fsa.sherpa.onnx.** { *; }
# zstd-jni looks up its classes and fields from native code.
-keep class com.github.luben.zstd.** { *; }
# libcassini_opus binds Java_io_codemyriad_cassini_NativeOpus_* by name.
-keep class io.codemyriad.cassini.NativeOpus { *; }
# libcassini_transcribe binds Java_io_codemyriad_cassini_engine_cohere_TranscribeNative_* by name (D-1341).
-keep class io.codemyriad.cassini.engine.cohere.TranscribeNative { native <methods>; }
# libcassini_silero_vad binds Java_io_codemyriad_cassini_engine_cohere_SileroFrameVadNative_* by name (D-1352).
-keep class io.codemyriad.cassini.engine.cohere.SileroFrameVadNative { native <methods>; }
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
