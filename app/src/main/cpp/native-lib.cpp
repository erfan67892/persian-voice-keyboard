#define _GNU_SOURCE
#include <jni.h>
#include <android/log.h>
#include <sched.h>
#include <cstdio>
#include <cstdlib>
#include <cstdint>
#include <cstring>
#include <fstream>
#include <mutex>
#include <string>
#include <vector>

#include "tinyasr.h"
#include "tinylid.h"

#define LOG_TAG "TinyAsrJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

int pin_to_big_cores() {
    int cap[CPU_SETSIZE];
    int n = 0;
    int max_cap = 0;
    int big = 0;

    for (; n < CPU_SETSIZE; ++n) {
        char path[64];
        snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE *f = fopen(path, "r");
        if (f == nullptr) break;
        if (fscanf(f, "%d", &cap[n]) != 1) cap[n] = 0;
        fclose(f);
        if (cap[n] > max_cap) max_cap = cap[n];
    }

    cpu_set_t set;
    CPU_ZERO(&set);
    for (int i = 0; i < n; ++i) {
        if (max_cap > 0 && cap[i] * 10 >= max_cap * 9) {
            CPU_SET(i, &set);
            big++;
        }
    }

    if (big > 0) {
        sched_setaffinity(0, sizeof(set), &set);
    }
    return big;
}

bool read_file_bytes(const char *path, std::vector<uint8_t> &out) {
    std::ifstream ifs(path, std::ios::binary | std::ios::ate);
    if (!ifs.is_open()) return false;
    std::streamsize size = ifs.tellg();
    if (size <= 0) return false;
    ifs.seekg(0, std::ios::beg);
    out.resize(static_cast<size_t>(size));
    return static_cast<bool>(ifs.read(reinterpret_cast<char *>(out.data()), size));
}

static std::mutex g_error_mutex;
static std::string g_last_error;

void set_last_error(const char *msg) {
    std::lock_guard<std::mutex> lock(g_error_mutex);
    g_last_error = (msg != nullptr) ? msg : "";
}

} // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_ir_tinyasr_keyboard_TinyAsrNative_nativeVersion(JNIEnv *, jobject) {
    return static_cast<jint>(tinyasr_version());
}

JNIEXPORT jstring JNICALL
Java_ir_tinyasr_keyboard_TinyAsrNative_nativeGetLastError(JNIEnv *env, jobject) {
    std::lock_guard<std::mutex> lock(g_error_mutex);
    return env->NewStringUTF(g_last_error.c_str());
}

JNIEXPORT jint JNICALL
Java_ir_tinyasr_keyboard_TinyAsrNative_nativePinToBigCores(JNIEnv *, jobject) {
    return static_cast<jint>(pin_to_big_cores());
}

JNIEXPORT jlong JNICALL
Java_ir_tinyasr_keyboard_TinyAsrNative_nativeLoadModel(
    JNIEnv *env,
    jobject,
    jstring asrPathJ,
    jstring vadPathJ,
    jint threads
) {
    if (asrPathJ == nullptr || vadPathJ == nullptr) {
        set_last_error("ASR or VAD path is null");
        return 0;
    }

    const char *asrPath = env->GetStringUTFChars(asrPathJ, nullptr);
    const char *vadPath = env->GetStringUTFChars(vadPathJ, nullptr);

    char err[512] = {0};
    tinyasr_models *models = tinyasr_load_file(asrPath, vadPath, err, sizeof(err));

    env->ReleaseStringUTFChars(asrPathJ, asrPath);
    env->ReleaseStringUTFChars(vadPathJ, vadPath);

    if (models == nullptr) {
        LOGE("tinyasr_load_file failed: %s", err);
        set_last_error(err);
        return 0;
    }

    int targetThreads = threads;
    if (targetThreads <= 0) {
        int big = pin_to_big_cores();
        targetThreads = (big > 0) ? big : 2;
    }
    tinyasr_set_threads(models, static_cast<uint32_t>(targetThreads));
    LOGI("Loaded tinyasr model (v%u, chunk=%ums, threads=%d, langs=%u)",
         tinyasr_version(),
         tinyasr_chunk_ms(models),
         targetThreads,
         tinyasr_lang_count(models));

    set_last_error("");
    return reinterpret_cast<jlong>(models);
}

JNIEXPORT void JNICALL
Java_ir_tinyasr_keyboard_TinyAsrNative_nativeFreeModel(JNIEnv *, jobject, jlong handle) {
    if (handle != 0) {
        tinyasr_free(reinterpret_cast<tinyasr_models *>(handle));
    }
}

JNIEXPORT jint JNICALL
Java_ir_tinyasr_keyboard_TinyAsrNative_nativeGetChunkMs(JNIEnv *, jobject, jlong handle) {
    if (handle == 0) return 0;
    return static_cast<jint>(tinyasr_chunk_ms(reinterpret_cast<tinyasr_models *>(handle)));
}

JNIEXPORT jobjectArray JNICALL
Java_ir_tinyasr_keyboard_TinyAsrNative_nativeGetLanguages(JNIEnv *env, jobject, jlong handle) {
    jclass strClass = env->FindClass("java/lang/String");
    if (handle == 0) {
        return env->NewObjectArray(0, strClass, nullptr);
    }
    auto *models = reinterpret_cast<tinyasr_models *>(handle);
    uint32_t count = tinyasr_lang_count(models);
    jobjectArray arr = env->NewObjectArray(static_cast<jsize>(count), strClass, nullptr);
    for (uint32_t i = 0; i < count; ++i) {
        const char *lang = tinyasr_lang(models, i);
        env->SetObjectArrayElement(arr, static_cast<jsize>(i), env->NewStringUTF(lang ? lang : ""));
    }
    return arr;
}

JNIEXPORT jlong JNICALL
Java_ir_tinyasr_keyboard_TinyAsrNative_nativeSessionNew(
    JNIEnv *env,
    jobject,
    jlong modelHandle,
    jstring langJ,
    jint beam,
    jboolean lowCpu
) {
    if (modelHandle == 0 || langJ == nullptr) {
        set_last_error("Invalid model handle or null language");
        return 0;
    }

    const char *lang = env->GetStringUTFChars(langJ, nullptr);
    char err[512] = {0};
    auto *models = reinterpret_cast<tinyasr_models *>(modelHandle);

    tinyasr_session *session = tinyasr_session_new(
        models,
        lang,
        nullptr,
        static_cast<uint32_t>(beam >= 0 ? beam : 0),
        lowCpu ? 1 : 0,
        err,
        sizeof(err)
    );

    env->ReleaseStringUTFChars(langJ, lang);

    if (session == nullptr) {
        LOGE("tinyasr_session_new failed: %s", err);
        set_last_error(err);
        return 0;
    }

    set_last_error("");
    return reinterpret_cast<jlong>(session);
}

JNIEXPORT jstring JNICALL
Java_ir_tinyasr_keyboard_TinyAsrNative_nativeSessionPush(
    JNIEnv *env,
    jobject,
    jlong sessionHandle,
    jfloatArray pcmJ,
    jint length
) {
    if (sessionHandle == 0 || pcmJ == nullptr || length <= 0) {
        return env->NewStringUTF("[]");
    }

    auto *session = reinterpret_cast<tinyasr_session *>(sessionHandle);
    jfloat *pcm = env->GetFloatArrayElements(pcmJ, nullptr);
    if (pcm == nullptr) {
        return env->NewStringUTF("[]");
    }

    const char *json = tinyasr_session_push(session, pcm, static_cast<size_t>(length));
    env->ReleaseFloatArrayElements(pcmJ, pcm, JNI_ABORT);

    return env->NewStringUTF(json != nullptr ? json : "[]");
}

JNIEXPORT jstring JNICALL
Java_ir_tinyasr_keyboard_TinyAsrNative_nativeSessionFinish(
    JNIEnv *env,
    jobject,
    jlong sessionHandle
) {
    if (sessionHandle == 0) {
        return env->NewStringUTF("[]");
    }
    auto *session = reinterpret_cast<tinyasr_session *>(sessionHandle);
    const char *json = tinyasr_session_finish(session);
    return env->NewStringUTF(json != nullptr ? json : "[]");
}

JNIEXPORT void JNICALL
Java_ir_tinyasr_keyboard_TinyAsrNative_nativeSessionFree(JNIEnv *, jobject, jlong sessionHandle) {
    if (sessionHandle != 0) {
        tinyasr_session_free(reinterpret_cast<tinyasr_session *>(sessionHandle));
    }
}

// --- Optional tinylid (spoken language identification) ---

JNIEXPORT jlong JNICALL
Java_ir_tinyasr_keyboard_TinyAsrNative_nativeLoadLid(
    JNIEnv *env,
    jobject,
    jstring lidPathJ,
    jstring vadPathJ
) {
    if (lidPathJ == nullptr) {
        set_last_error("LID path is null");
        return 0;
    }

    const char *lidPath = env->GetStringUTFChars(lidPathJ, nullptr);
    std::vector<uint8_t> lidBytes;
    bool ok = read_file_bytes(lidPath, lidBytes);
    env->ReleaseStringUTFChars(lidPathJ, lidPath);

    if (!ok) {
        set_last_error("Failed to read tinylid.bin");
        return 0;
    }

    TinylidModel *lid = tinylid_load(lidBytes.data(), lidBytes.size());
    if (lid == nullptr) {
        set_last_error("tinylid_load failed: invalid model");
        return 0;
    }

    if (vadPathJ != nullptr) {
        const char *vadPath = env->GetStringUTFChars(vadPathJ, nullptr);
        std::vector<uint8_t> vadBytes;
        if (read_file_bytes(vadPath, vadBytes)) {
            tinylid_set_vad(lid, vadBytes.data(), vadBytes.size());
        }
        env->ReleaseStringUTFChars(vadPathJ, vadPath);
    }

    tinylid_set_threads(lid, 2);
    set_last_error("");
    return reinterpret_cast<jlong>(lid);
}

JNIEXPORT void JNICALL
Java_ir_tinyasr_keyboard_TinyAsrNative_nativeFreeLid(JNIEnv *, jobject, jlong lidHandle) {
    if (lidHandle != 0) {
        tinylid_free(reinterpret_cast<TinylidModel *>(lidHandle));
    }
}

JNIEXPORT jint JNICALL
Java_ir_tinyasr_keyboard_TinyAsrNative_nativeSpeechSamples(
    JNIEnv *env,
    jobject,
    jlong lidHandle,
    jfloatArray pcmJ,
    jint length
) {
    if (lidHandle == 0 || pcmJ == nullptr || length <= 0 || length > env->GetArrayLength(pcmJ)) {
        return -1;
    }
    jfloat *pcm = env->GetFloatArrayElements(pcmJ, nullptr);
    if (pcm == nullptr) {
        return -1;
    }
    std::vector<float> speech(static_cast<size_t>(length));
    int64_t n = tinylid_speech(reinterpret_cast<TinylidModel *>(lidHandle), pcm,
                               static_cast<size_t>(length), speech.data());
    env->ReleaseFloatArrayElements(pcmJ, pcm, JNI_ABORT);
    return static_cast<jint>(n);
}

JNIEXPORT jstring JNICALL
Java_ir_tinyasr_keyboard_TinyAsrNative_nativeDetectLanguage(
    JNIEnv *env,
    jobject,
    jlong lidHandle,
    jfloatArray pcmJ,
    jint length,
    jstring candidatesJ
) {
    if (lidHandle == 0 || pcmJ == nullptr || length <= 0 || length > env->GetArrayLength(pcmJ)) {
        return env->NewStringUTF("");
    }

    auto *lid = reinterpret_cast<TinylidModel *>(lidHandle);
    const char *candidates = (candidatesJ != nullptr) ? env->GetStringUTFChars(candidatesJ, nullptr) : "en,fa";
    jfloat *pcm = env->GetFloatArrayElements(pcmJ, nullptr);

    char langOut[32] = {0};
    float prob = 0.0f;
    int32_t res = 0;
    if (pcm != nullptr) {
        res = tinylid_detect(lid, pcm, static_cast<size_t>(length), candidates, langOut, sizeof(langOut), &prob);
        env->ReleaseFloatArrayElements(pcmJ, pcm, JNI_ABORT);
    }

    if (candidatesJ != nullptr) {
        env->ReleaseStringUTFChars(candidatesJ, candidates);
    }

    if (res == 1 && langOut[0] != '\0') {
        LOGI("tinylid detected: %s (p=%.3f)", langOut, prob);
        return env->NewStringUTF(langOut);
    }
    return env->NewStringUTF("");
}

} // extern "C"
