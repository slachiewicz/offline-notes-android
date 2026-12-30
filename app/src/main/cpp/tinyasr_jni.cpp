// JNI bridge: speech-to-text with tinyasr (tinyasr.cmake), for files and live.
// Words come back as the JSON tinyasr writes; Tinyasr.kt turns them into lines.

#include <jni.h>

#include <chrono>
#include <string>
#include <vector>

#include "jni_util.h"
#include "tinyasr.h"

namespace {

// Greedy, not tinyasr's default beam of 4, which drops whole stretches of fast talk
// (https://github.com/dkaraush/tinyasr/issues/91): against another transcript of a
// 51-minute Polish conversation the beam missed 17 runs of 8 or more words, the
// longest 76; greedy missed 6. On read sentences greedy costs 0.5 points of WER.
constexpr uint32_t BEAM = 1;

std::vector<float> to_floats(JNIEnv *env, jfloatArray a) {
    std::vector<float> out(static_cast<size_t>(env->GetArrayLength(a)));
    env->GetFloatArrayRegion(a, 0, static_cast<jsize>(out.size()), out.data());
    return out;
}

// Lets a live session space its re-decodes by how long they take on this phone.
double seconds() {
    return std::chrono::duration<double>(std::chrono::steady_clock::now().time_since_epoch()).count();
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_dev_offlinenotes_Native_tinyasrOpen(JNIEnv *env, jobject, jstring jAsr, jstring jVad, jint threads) {
    char err[512] = "";
    tinyasr_models *m = tinyasr_load_file(to_std(env, jAsr).c_str(), to_std(env, jVad).c_str(), err, sizeof err);
    if (!m) {
        throw_java(env, "java/lang/IllegalStateException", std::string("Cannot load tinyasr model: ") + err);
        return 0;
    }
    tinyasr_set_threads(m, static_cast<uint32_t>(threads));
    return reinterpret_cast<jlong>(m);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_offlinenotes_Native_tinyasrClose(JNIEnv *, jobject, jlong handle) {
    tinyasr_free(reinterpret_cast<tinyasr_models *>(handle));
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_offlinenotes_Native_tinyasrFileOpen(JNIEnv *env, jobject, jlong handle, jstring jLang) {
    char err[512] = "";
    tinyasr_file *f = tinyasr_file_new(reinterpret_cast<tinyasr_models *>(handle), to_std(env, jLang).c_str(), BEAM,
                                       err, sizeof err);
    if (!f) throw_java(env, "java/lang/IllegalStateException", err);
    return reinterpret_cast<jlong>(f);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_dev_offlinenotes_Native_tinyasrFilePush(JNIEnv *env, jobject, jlong file, jfloatArray jSamples, jboolean last) {
    auto *f = reinterpret_cast<tinyasr_file *>(file);
    const std::vector<float> pcm = to_floats(env, jSamples);
    if (!pcm.empty()) tinyasr_file_push(f, pcm.data(), pcm.size());
    if (last) tinyasr_file_finish(f);

    // Each piece is a JSON array of words; join them into one.
    std::string out = "[";
    while (!g_cancel) {
        const char *piece = tinyasr_file_next(f);
        if (!piece) break;
        const std::string p(piece);
        if (p.size() > 2) {
            if (out.size() > 1) out += ',';
            out.append(p, 1, p.size() - 2);
        }
    }
    out += ']';
    if (g_cancel) {
        throw_java(env, "java/util/concurrent/CancellationException", "Transcription cancelled");
        return nullptr;
    }
    return std_to_bytes(env, out);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_offlinenotes_Native_tinyasrFileClose(JNIEnv *, jobject, jlong file) {
    tinyasr_file_free(reinterpret_cast<tinyasr_file *>(file));
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_offlinenotes_Native_tinyasrLiveOpen(JNIEnv *env, jobject, jlong handle, jstring jLang) {
    char err[512] = "";
    tinyasr_session *s = tinyasr_session_new(reinterpret_cast<tinyasr_models *>(handle), to_std(env, jLang).c_str(),
                                             seconds, BEAM, /*low_cpu=*/0, err, sizeof err);
    if (!s) throw_java(env, "java/lang/IllegalStateException", err);
    return reinterpret_cast<jlong>(s);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_dev_offlinenotes_Native_tinyasrLivePush(JNIEnv *env, jobject, jlong session, jfloatArray jSamples) {
    const std::vector<float> pcm = to_floats(env, jSamples);
    const char *events = tinyasr_session_push(reinterpret_cast<tinyasr_session *>(session), pcm.data(), pcm.size());
    return std_to_bytes(env, events ? events : "[]");
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_dev_offlinenotes_Native_tinyasrLiveFinish(JNIEnv *env, jobject, jlong session) {
    const char *events = tinyasr_session_finish(reinterpret_cast<tinyasr_session *>(session));
    return std_to_bytes(env, events ? events : "[]");
}

extern "C" JNIEXPORT void JNICALL
Java_dev_offlinenotes_Native_tinyasrLiveClose(JNIEnv *, jobject, jlong session) {
    tinyasr_session_free(reinterpret_cast<tinyasr_session *>(session));
}
