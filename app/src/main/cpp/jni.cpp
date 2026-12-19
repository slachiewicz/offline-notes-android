// JNI bridge: speech-to-text with whisper.cpp and note generation with llama.cpp.
// Everything runs on the device; nothing here opens a network connection.

#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <mutex>
#include <cstring>
#include <string>
#include <vector>

#include "llama.h"
#include "whisper.h"

#define TAG "offlinenotes"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

static std::atomic<bool> g_cancel{false};
// Percent of the current whisper_full call, for a progress bar on long windows.
static std::atomic<int> g_whisper_progress{0};

namespace {

void throw_java(JNIEnv *env, const char *cls, const std::string &msg) {
    if (env->ExceptionCheck()) return;  // a Kotlin callback already threw; let that one surface
    jclass c = env->FindClass(cls);
    if (c) env->ThrowNew(c, msg.c_str());
}

std::string to_std(JNIEnv *env, jstring s) {
    const char *chars = env->GetStringUTFChars(s, nullptr);
    std::string out(chars);
    env->ReleaseStringUTFChars(s, chars);
    return out;
}

// Java strings from GetStringUTFChars are "modified UTF-8"; for text we pass
// byte arrays both ways so emoji and other 4-byte sequences survive intact.
std::string bytes_to_std(JNIEnv *env, jbyteArray a) {
    const jsize n = env->GetArrayLength(a);
    std::string out(static_cast<size_t>(n), '\0');
    env->GetByteArrayRegion(a, 0, n, reinterpret_cast<jbyte *>(out.data()));
    return out;
}

jbyteArray std_to_bytes(JNIEnv *env, const std::string &s) {
    jbyteArray a = env->NewByteArray(static_cast<jsize>(s.size()));
    env->SetByteArrayRegion(a, 0, static_cast<jsize>(s.size()), reinterpret_cast<const jbyte *>(s.data()));
    return a;
}

// Length of the longest prefix of `s` that ends on a UTF-8 character boundary.
size_t utf8_complete_prefix(const std::string &s) {
    size_t i = s.size();
    size_t back = 0;
    while (i > 0 && back < 4) {
        const auto c = static_cast<unsigned char>(s[i - 1]);
        if ((c & 0xC0) != 0x80) {  // lead byte or ASCII
            size_t need = (c < 0x80) ? 1 : (c >> 5) == 0x6 ? 2 : (c >> 4) == 0xE ? 3 : (c >> 3) == 0x1E ? 4 : 1;
            return (back + 1 >= need) ? s.size() : i - 1;
        }
        --i;
        ++back;
    }
    return s.size();
}

struct Listener {
    JNIEnv *env;
    jobject obj;
    jmethodID on_stage;
    jmethodID on_text;

    // Stages reported through onStage(stage, percent); see NativeListener.
    static constexpr int LOADING = 0;
    static constexpr int READING = 1;
    // Facts for the stats screen; the second argument is the value, not a percentage.
    static constexpr int PROMPT_TOKENS = 2;
    static constexpr int CONTEXT = 3;

    Listener(JNIEnv *e, jobject o) : env(e), obj(o) {
        jclass c = env->GetObjectClass(o);
        on_stage = env->GetMethodID(c, "onStage", "(II)V");
        on_text = env->GetMethodID(c, "onText", "([B)V");
    }
    // A Kotlin exception in a callback stops the native loop through the cancel
    // flag; the pending exception is what the caller then sees.
    void stage(int s, int p) const {
        if (env->ExceptionCheck()) return;
        env->CallVoidMethod(obj, on_stage, s, p);
        if (env->ExceptionCheck()) g_cancel = true;
    }
    void text(const std::string &s) const {
        if (env->ExceptionCheck()) return;
        jbyteArray a = std_to_bytes(env, s);
        env->CallVoidMethod(obj, on_text, a);
        env->DeleteLocalRef(a);
        if (env->ExceptionCheck()) g_cancel = true;
    }
};

std::once_flag g_backend_once;

// The note model, kept loaded between generate() calls of one note job: a long
// meeting is noted in parts and merged, and loading Bielik took about 6 s each
// time. llmPreload() loads it while Whisper or Parakeet is still transcribing;
// g_llm_mutex is held while loading, so generate() waits for a preload in
// flight instead of loading a second copy. llmRelease() frees it after the job.
std::mutex g_llm_mutex;
llama_model *g_llm = nullptr;
std::string g_llm_path;

void free_llm_locked() {
    if (g_llm) llama_model_free(g_llm);
    g_llm = nullptr;
    g_llm_path.clear();
}

llama_model *load_llm_locked(const std::string &path, llama_progress_callback cb, void *ud) {
    if (g_llm && g_llm_path == path) return g_llm;
    free_llm_locked();
    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;
    mparams.progress_callback = cb;
    mparams.progress_callback_user_data = ud;
    g_llm = llama_model_load_from_file(path.c_str(), mparams);
    if (g_llm) g_llm_path = path;
    return g_llm;
}

// "[hh:mm:ss] " for a time in seconds.
std::string stamp(int64_t t) {
    char ts[32];
    snprintf(ts, sizeof ts, "[%02lld:%02lld:%02lld] ", (long long) (t / 3600), (long long) (t / 60 % 60),
             (long long) (t % 60));
    return ts;
}

}  // namespace

// The cancel flag is shared by every native call. Kotlin clears it once when a
// job starts (resetCancel), not each call, so a cancel pressed between two
// calls is not lost.
extern "C" JNIEXPORT void JNICALL
Java_dev_offlinenotes_Native_cancel(JNIEnv *, jobject) {
    g_cancel = true;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_offlinenotes_Native_resetCancel(JNIEnv *, jobject) {
    g_cancel = false;
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_offlinenotes_Native_systemInfo(JNIEnv *env, jobject) {
    return env->NewStringUTF(whisper_print_system_info());
}

// ---------------------------------------------------------------------------
// Whisper: one context kept open for a whole recording or file, fed with
// chunks (cut at pauses when live, or windows of a few minutes for a file),
// so memory does not grow with the length of the meeting.
// ---------------------------------------------------------------------------

extern "C" JNIEXPORT jlong JNICALL
Java_dev_offlinenotes_Native_whisperOpen(JNIEnv *env, jobject, jstring jModel) {
    const std::string model = to_std(env, jModel);
    whisper_context_params cparams = whisper_context_default_params();
    cparams.use_gpu = false;
    whisper_context *ctx = whisper_init_from_file_with_params(model.c_str(), cparams);
    if (!ctx) throw_java(env, "java/lang/IllegalStateException", "Cannot load Whisper model: " + model);
    return reinterpret_cast<jlong>(ctx);
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_offlinenotes_Native_whisperProgress(JNIEnv *, jobject) {
    return g_whisper_progress.load();
}

extern "C" JNIEXPORT void JNICALL
Java_dev_offlinenotes_Native_whisperClose(JNIEnv *, jobject, jlong handle) {
    if (handle) whisper_free(reinterpret_cast<whisper_context *>(handle));
}

// Transcribes one chunk; returns lines stamped with absolute time
// (offsetSec is where the chunk starts in the recording).
extern "C" JNIEXPORT jbyteArray JNICALL
Java_dev_offlinenotes_Native_whisperChunk(JNIEnv *env, jobject, jlong handle, jfloatArray jSamples, jstring jLang,
                                          jint threads, jbyteArray jPrompt, jlong offsetSec, jint beamSize) {
    auto *ctx = reinterpret_cast<whisper_context *>(handle);
    const std::string lang = to_std(env, jLang);
    const std::string prompt = bytes_to_std(env, jPrompt);

    whisper_full_params p = whisper_full_default_params(beamSize > 1 ? WHISPER_SAMPLING_BEAM_SEARCH : WHISPER_SAMPLING_GREEDY);
    if (beamSize > 1) p.beam_search.beam_size = beamSize;
    p.n_threads = threads;
    p.abort_callback = [](void *) { return g_cancel.load(); };
    p.abort_callback_user_data = nullptr;
    g_whisper_progress = 0;
    p.progress_callback = [](whisper_context *, whisper_state *, int progress, void *) { g_whisper_progress = progress; };
    p.progress_callback_user_data = nullptr;
    p.language = lang.c_str();
    p.detect_language = false;
    p.translate = false;
    p.print_progress = false;
    p.print_realtime = false;
    p.print_timestamps = false;
    p.print_special = false;
    p.no_context = true;
    p.suppress_blank = true;
    p.suppress_nst = true;
    // The tail of the text so far keeps names and spelling consistent across chunks.
    p.initial_prompt = prompt.empty() ? nullptr : prompt.c_str();

    jfloat *samples = env->GetFloatArrayElements(jSamples, nullptr);
    const jsize n_samples = env->GetArrayLength(jSamples);
    const int rc = whisper_full(ctx, p, samples, n_samples);
    env->ReleaseFloatArrayElements(jSamples, samples, JNI_ABORT);
    if (rc != 0) {
        if (g_cancel) throw_java(env, "java/util/concurrent/CancellationException", "Transcription cancelled");
        else throw_java(env, "java/lang/IllegalStateException", "whisper_full failed: " + std::to_string(rc));
        return nullptr;
    }

    std::string out;
    const int n = whisper_full_n_segments(ctx);
    for (int i = 0; i < n; ++i) {
        out += stamp(offsetSec + whisper_full_get_segment_t0(ctx, i) / 100);
        out += whisper_full_get_segment_text(ctx, i);
        out += '\n';
    }
    return std_to_bytes(env, out);
}

// ---------------------------------------------------------------------------
// LLM
// ---------------------------------------------------------------------------

extern "C" JNIEXPORT jbyteArray JNICALL
Java_dev_offlinenotes_Native_generate(JNIEnv *env, jobject, jstring jModel, jbyteArray jSystem, jbyteArray jUser,
                                      jint nCtx, jint maxTokens, jint threads, jint nBatch, jint nUbatch,
                                      jint threadsBatch, jint flashAttn, jobject jListener) {
    std::call_once(g_backend_once, [] { llama_backend_init(); });

    const std::string model_path = to_std(env, jModel);
    const std::string system = bytes_to_std(env, jSystem);
    const std::string user = bytes_to_std(env, jUser);
    Listener listener(env, jListener);

    // Held to the end: llmRelease() must not free the model while it is in use.
    std::lock_guard<std::mutex> llm_lock(g_llm_mutex);
    // Loading (unless preloaded) runs on this thread, so the callback may call back into Kotlin.
    llama_model *model = load_llm_locked(model_path, [](float p, void *ud) {
        static_cast<const Listener *>(ud)->stage(Listener::LOADING, static_cast<int>(100 * p));
        return !g_cancel.load();
    }, &listener);
    if (!model) {
        throw_java(env, "java/lang/IllegalStateException", "Cannot load model: " + model_path);
        return nullptr;
    }
    const llama_vocab *vocab = llama_model_get_vocab(model);

    // Format with the chat template stored in the GGUF file (ChatML for Bielik,
    // Gemma's own for Gemma), so the same code serves both models.
    const char *tmpl = llama_model_chat_template(model, nullptr);
    if (!tmpl) tmpl = "chatml";
    llama_chat_message msgs[2] = {{"system", system.c_str()}, {"user", user.c_str()}};
    std::vector<char> buf(2 * (system.size() + user.size()) + 1024);
    int32_t len = llama_chat_apply_template(tmpl, msgs, 2, true, buf.data(), (int32_t) buf.size());
    if (len > (int32_t) buf.size()) {
        buf.resize(len);
        len = llama_chat_apply_template(tmpl, msgs, 2, true, buf.data(), (int32_t) buf.size());
    }
    if (len < 0) {
        throw_java(env, "java/lang/IllegalStateException", "Model has no supported chat template");
        return nullptr;
    }
    const std::string prompt(buf.data(), len);

    const int n_prompt_max = -llama_tokenize(vocab, prompt.c_str(), (int32_t) prompt.size(), nullptr, 0, true, true);
    std::vector<llama_token> tokens(n_prompt_max);
    const int n_prompt = llama_tokenize(vocab, prompt.c_str(), (int32_t) prompt.size(), tokens.data(),
                                        (int32_t) tokens.size(), true, true);

    const int n_ctx_train = llama_model_n_ctx_train(model);
    const int n_ctx = std::min<int>(nCtx, n_ctx_train > 0 ? n_ctx_train : nCtx);
    if (n_prompt + maxTokens > n_ctx) {
        // Kotlin catches this prefix and retries with a smaller transcript chunk.
        throw_java(env, "java/lang/IllegalArgumentException",
                   "PROMPT_TOO_LONG:" + std::to_string(n_prompt) + ":" + std::to_string(n_ctx));
        return nullptr;
    }

    const auto t_ctx = std::chrono::steady_clock::now();
    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = n_ctx;
    cparams.n_batch = nBatch;
    cparams.n_ubatch = std::min(nUbatch, nBatch);
    cparams.n_threads = threads;
    cparams.n_threads_batch = threadsBatch;
    cparams.flash_attn_type = static_cast<llama_flash_attn_type>(flashAttn);
    // Without this a cancel is only seen between batches of 512 prompt tokens.
    cparams.abort_callback = [](void *) { return g_cancel.load(); };
    cparams.abort_callback_data = nullptr;
    llama_context *ctx = llama_init_from_model(model, cparams);
    if (!ctx) {
        throw_java(env, "java/lang/IllegalStateException", "Cannot create llama context");
        return nullptr;
    }

    // Near-greedy decoding: a meeting note should repeat what was said, not be creative.
    llama_sampler *smpl = llama_sampler_chain_init(llama_sampler_chain_default_params());
    llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
    llama_sampler_chain_add(smpl, llama_sampler_init_penalties(llama_vocab_n_tokens(vocab), 256, 1.1f, 0.0f, 0.0f));
    llama_sampler_chain_add(smpl, llama_sampler_init_greedy());

    llama_batch_ext *batch = llama_batch_ext_init(ctx);
    const int n_batch = (int) llama_n_batch(ctx);
    const auto ms_since = [](std::chrono::steady_clock::time_point t) {
        return (long long) std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - t).count();
    };
    const long long ctx_ms = ms_since(t_ctx);
    const auto t_prompt = std::chrono::steady_clock::now();
    listener.stage(Listener::PROMPT_TOKENS, n_prompt);
    listener.stage(Listener::CONTEXT, n_ctx);

    auto fill = [&](const llama_token *t, int n, llama_pos pos0) {
        llama_batch_ext_clear(batch);
        for (int i = 0; i < n; ++i) {
            const int32_t idx = llama_batch_ext_add_token(batch, 0, t[i]);
            const llama_pos pos = pos0 + i;
            llama_batch_ext_set_pos(batch, idx, &pos);
        }
        llama_batch_ext_set_output_logits(batch, n - 1, true);
    };

    std::string error;
    llama_pos n_pos = 0;
    for (int off = 0; off < n_prompt && error.empty(); off += n_batch) {
        const int n = std::min(n_batch, n_prompt - off);
        fill(tokens.data() + off, n, n_pos);
        if (llama_process(ctx, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) error = "prompt decode failed";
        n_pos += n;
        listener.stage(Listener::READING, 100 * (off + n) / n_prompt);
        if (g_cancel) error = "cancelled";
    }
    LOGI("llm ctx %d in %lld ms, prompt %d tokens in %lld ms (batch %d, ubatch %d, threads %d/%d, fa %d)",
         n_ctx, ctx_ms, n_prompt, ms_since(t_prompt), nBatch, (int) cparams.n_ubatch, threads, threadsBatch, flashAttn);

    std::string out;
    std::string pending;  // bytes not yet sent because they end mid-character
    for (int i = 0; i < maxTokens && error.empty(); ++i) {
        if (g_cancel) {
            error = "cancelled";
            break;
        }
        const llama_token tok = llama_sampler_sample(smpl, ctx, -1);
        if (llama_vocab_is_eog(vocab, tok)) break;

        char piece[256];
        const int np = llama_token_to_piece(vocab, tok, piece, sizeof piece, 0, false);
        if (np > 0) {
            pending.append(piece, np);
            const size_t ok = utf8_complete_prefix(pending);
            if (ok > 0) {
                const std::string done = pending.substr(0, ok);
                out += done;
                listener.text(done);
                pending.erase(0, ok);
            }
        }

        fill(&tok, 1, n_pos);
        if (llama_process(ctx, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) error = g_cancel ? "cancelled" : "decode failed";
        n_pos += 1;
    }
    out += pending;

    llama_batch_ext_free(batch);
    llama_sampler_free(smpl);
    llama_free(ctx); // the model stays loaded for the next part; see llmRelease

    if (error == "cancelled") {
        throw_java(env, "java/util/concurrent/CancellationException", "Generation cancelled");
        return nullptr;
    }
    if (!error.empty()) {
        throw_java(env, "java/lang/IllegalStateException", error);
        return nullptr;
    }
    return std_to_bytes(env, out);
}

// Loads the note model ahead of generate(); returns the load time in ms, 0 when
// it was already loaded, -1 when loading failed or was cancelled.
extern "C" JNIEXPORT jlong JNICALL
Java_dev_offlinenotes_Native_llmPreload(JNIEnv *env, jobject, jstring jModel) {
    std::call_once(g_backend_once, [] { llama_backend_init(); });
    const std::string path = to_std(env, jModel);
    std::lock_guard<std::mutex> lock(g_llm_mutex);
    if (g_llm && g_llm_path == path) return 0;
    const auto t0 = std::chrono::steady_clock::now();
    llama_model *m = load_llm_locked(path, [](float, void *) { return !g_cancel.load(); }, nullptr);
    if (!m) return -1;
    return std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - t0).count();
}

extern "C" JNIEXPORT void JNICALL
Java_dev_offlinenotes_Native_llmRelease(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lock(g_llm_mutex);
    free_llm_locked();
}
