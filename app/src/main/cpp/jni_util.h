// Helpers shared by the JNI bridges.
#pragma once

#include <jni.h>

#include <atomic>
#include <string>

// The cancel flag shared by every native call; see Native.cancel.
extern std::atomic<bool> g_cancel;

inline void throw_java(JNIEnv *env, const char *cls, const std::string &msg) {
    if (env->ExceptionCheck()) return;  // a Kotlin callback already threw; let that one surface
    jclass c = env->FindClass(cls);
    if (c) env->ThrowNew(c, msg.c_str());
}

inline std::string to_std(JNIEnv *env, jstring s) {
    const char *chars = env->GetStringUTFChars(s, nullptr);
    std::string out(chars);
    env->ReleaseStringUTFChars(s, chars);
    return out;
}

// Java strings from GetStringUTFChars are "modified UTF-8"; for text we pass
// byte arrays both ways so emoji and other 4-byte sequences survive intact.
inline std::string bytes_to_std(JNIEnv *env, jbyteArray a) {
    const jsize n = env->GetArrayLength(a);
    std::string out(static_cast<size_t>(n), '\0');
    env->GetByteArrayRegion(a, 0, n, reinterpret_cast<jbyte *>(out.data()));
    return out;
}

inline jbyteArray std_to_bytes(JNIEnv *env, const std::string &s) {
    jbyteArray a = env->NewByteArray(static_cast<jsize>(s.size()));
    env->SetByteArrayRegion(a, 0, static_cast<jsize>(s.size()), reinterpret_cast<const jbyte *>(s.data()));
    return a;
}
