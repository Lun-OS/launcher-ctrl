#include <jni.h>
#include <string>

extern "C" JNIEXPORT jstring JNICALL
Java_vip_lunos_oplus_launcher_1ctrl_MainActivity_stringFromJNI(
        JNIEnv* env,
        jobject /* this */) {
    std::string hello = "Hello from C++";
    return env->NewStringUTF(hello.c_str());
}