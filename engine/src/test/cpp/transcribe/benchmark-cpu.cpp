#include <asm/hwcap.h>
#include <jni.h>
#include <sys/auxv.h>

// Linked only into the instrumentation APK's reference library.
extern "C" JNIEXPORT jboolean JNICALL
Java_io_codemyriad_zirmeto_CohereInferenceDeviceTest_hasI8mm(JNIEnv *, jobject) {
    return (getauxval(AT_HWCAP) & HWCAP_ASIMDDP) && (getauxval(AT_HWCAP2) & HWCAP2_I8MM);
}
