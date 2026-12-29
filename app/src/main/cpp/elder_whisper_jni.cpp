#include <jni.h>
#include <android/log.h>
#include <string>
#include "whisper.h"

#define TAG "ElderWhisperJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_phoneuse_elder_WhisperCppAsr_nativeInitContext(
        JNIEnv *env,
        jobject /*thiz*/,
        jstring model_path_jstr) {
    if (model_path_jstr == nullptr) return 0;
    const char *model_path = env->GetStringUTFChars(model_path_jstr, nullptr);
    if (model_path == nullptr) return 0;

    struct whisper_context_params cparams = whisper_context_default_params();
    cparams.use_gpu = false;
    cparams.flash_attn = true;

    LOGI("Loading GGML Whisper model from %s (flash_attn=1)", model_path);
    struct whisper_context *ctx = whisper_init_from_file_with_params(model_path, cparams);
    env->ReleaseStringUTFChars(model_path_jstr, model_path);

    if (ctx == nullptr) {
        LOGW("Failed to initialize whisper_context");
        return 0;
    }
    return reinterpret_cast<jlong>(ctx);
}

JNIEXPORT void JNICALL
Java_com_phoneuse_elder_WhisperCppAsr_nativeFreeContext(
        JNIEnv * /*env*/,
        jobject /*thiz*/,
        jlong ctx_ptr) {
    auto *ctx = reinterpret_cast<struct whisper_context *>(ctx_ptr);
    if (ctx != nullptr) {
        whisper_free(ctx);
    }
}

JNIEXPORT jstring JNICALL
Java_com_phoneuse_elder_WhisperCppAsr_nativeTranscribe(
        JNIEnv *env,
        jobject /*thiz*/,
        jlong ctx_ptr,
        jfloatArray samples_jarr,
        jint num_threads,
        jint audio_ctx,
        jstring lang_jstr) {
    auto *ctx = reinterpret_cast<struct whisper_context *>(ctx_ptr);
    if (ctx == nullptr || samples_jarr == nullptr) {
        return env->NewStringUTF("");
    }

    const jsize n_samples = env->GetArrayLength(samples_jarr);
    if (n_samples <= 0) {
        return env->NewStringUTF("");
    }

    jfloat *samples = env->GetFloatArrayElements(samples_jarr, nullptr);
    if (samples == nullptr) {
        return env->NewStringUTF("");
    }

    const char *lang_chars = (lang_jstr != nullptr) ? env->GetStringUTFChars(lang_jstr, nullptr) : nullptr;

    struct whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.n_threads = (num_threads > 0) ? num_threads : 4;
    params.language = (lang_chars != nullptr && lang_chars[0] != '\0') ? lang_chars : "zh";
    params.detect_language = false;
    params.translate = false;
    params.no_context = true;
    // Keep timestamps enabled so Whisper sees the end-of-speech timestamp and emits <|endoftext|>
    // instead of looping the same phrase across trailing silence padding.
    params.no_timestamps = false;
    params.single_segment = true;
    params.suppress_blank = true;
    params.suppress_nst = true;
    params.print_special = false;
    params.print_progress = false;
    params.print_realtime = false;
    params.print_timestamps = false;

    // Avoid costly multi-temperature fallback retries on short voice commands
    params.temperature = 0.0f;
    params.temperature_inc = 0.0f;
    params.greedy.best_of = 1;
    const float duration_sec = n_samples / 16000.0f;
    int dyn_max_tokens = static_cast<int>(duration_sec * 10.0f) + 12;
    if (dyn_max_tokens < 20) dyn_max_tokens = 20;
    if (dyn_max_tokens > 96) dyn_max_tokens = 96;
    params.max_tokens = dyn_max_tokens;

    const int max_ctx = whisper_n_audio_ctx(ctx);
    if (audio_ctx > 0 && audio_ctx <= max_ctx) {
        params.audio_ctx = audio_ctx;
    } else {
        params.audio_ctx = 0;
    }

    whisper_reset_timings(ctx);
    LOGI("Running whisper_full: samples=%d (%.2fs), audio_ctx=%d/%d, threads=%d, lang=%s",
         (int) n_samples, n_samples / 16000.0f, params.audio_ctx, max_ctx, params.n_threads, params.language);

    const int rc = whisper_full(ctx, params, samples, n_samples);

    env->ReleaseFloatArrayElements(samples_jarr, samples, JNI_ABORT);
    if (lang_chars != nullptr) {
        env->ReleaseStringUTFChars(lang_jstr, lang_chars);
    }

    if (rc != 0) {
        LOGW("whisper_full failed with code %d", rc);
        return env->NewStringUTF("");
    }

    const struct whisper_timings *timings = whisper_get_timings(ctx);
    if (timings != nullptr) {
        LOGI("whisper_full done: encode=%.0f ms, decode=%.0f ms", timings->encode_ms, timings->decode_ms);
    }

    std::string out;
    const int n_segments = whisper_full_n_segments(ctx);
    for (int i = 0; i < n_segments; ++i) {
        const char *seg = whisper_full_get_segment_text(ctx, i);
        if (seg != nullptr) {
            out += seg;
        }
    }
    return env->NewStringUTF(out.c_str());
}

} // extern "C"
