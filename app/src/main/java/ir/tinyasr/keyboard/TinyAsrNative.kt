package ir.tinyasr.keyboard

/**
 * JNI wrapper over TinyASR C API v10 (tinyasr.h) and optional spoken language ID (tinylid.h).
 *
 * Important: TinyASR v10 accepts EXACTLY ONE language code per session ("fa" or "en").
 * Passing null, empty, or comma-separated lists causes tinyasr_session_new to return null.
 */
object TinyAsrNative {
    init {
        System.loadLibrary("tinyasr_jni")
    }

    external fun nativeVersion(): Int
    external fun nativeGetLastError(): String
    external fun nativePinToBigCores(): Int

    external fun nativeLoadModel(asrPath: String, vadPath: String, threads: Int): Long
    external fun nativeFreeModel(handle: Long)
    external fun nativeGetChunkMs(handle: Long): Int
    external fun nativeGetLanguages(handle: Long): Array<String>

    external fun nativeSessionNew(
        modelHandle: Long,
        lang: String,
        beam: Int,
        lowCpu: Boolean
    ): Long

    external fun nativeSessionPush(
        sessionHandle: Long,
        pcm: FloatArray,
        length: Int
    ): String

    external fun nativeSessionFinish(sessionHandle: Long): String
    external fun nativeSessionFree(sessionHandle: Long)

    // Optional tinylid for auto EN/FA detection when using en-fa.tzf
    external fun nativeLoadLid(lidPath: String, vadPath: String?): Long
    external fun nativeFreeLid(lidHandle: Long)
    /** Samples of speech (per Silero VAD) in [pcm], or -1 if unknown. */
    external fun nativeSpeechSamples(lidHandle: Long, pcm: FloatArray, length: Int): Int

    external fun nativeDetectLanguage(
        lidHandle: Long,
        pcm: FloatArray,
        length: Int,
        candidates: String
    ): String
}
