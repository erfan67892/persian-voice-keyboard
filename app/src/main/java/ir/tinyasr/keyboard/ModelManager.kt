package ir.tinyasr.keyboard

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.GZIPInputStream

enum class VoiceMode(val prefValue: String) {
    FA("fa"),
    EN_FA("en-fa");

    companion object {
        fun fromPref(value: String?): VoiceMode =
            entries.firstOrNull { it.prefValue == value } ?: FA
    }
}

enum class ModelKind(val targetFileName: String, val displayName: String) {
    FA("fa.tzf", "مدل فارسی (fa.tzf)"),
    EN_FA("en-fa.tzf", "مدل دوزبانه (en-fa.tzf)"),
    VAD("silero_vad.onnx", "تشخیص گفتار (silero_vad.onnx)"),
    LID("tinylid.bin", "تشخیص خودکار زبان (tinylid.bin)")
}

data class ModelStatus(
    val faReady: Boolean,
    val faSizeMb: Float,
    val enFaReady: Boolean,
    val enFaSizeMb: Float,
    val vadReady: Boolean,
    val vadSizeMb: Float,
    val lidReady: Boolean,
    val lidSizeMb: Float,
    val externalDropPath: String
)

/**
 * Manages offline TinyASR model files in app internal storage (files/models/).
 * TinyASR C API expects uncompressed .tzf, .onnx, and .bin files; this manager
 * transparently decompresses .gz archives selected via Storage Access Framework
 * or pushed via ADB into Android/data/ir.tinyasr.keyboard/files/models/.
 */
class ModelManager(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val modelsDir: File = File(context.filesDir, "models").apply { mkdirs() }
    val externalDropDir: File? = context.getExternalFilesDir("models")?.apply { mkdirs() }

    fun getFile(kind: ModelKind): File = File(modelsDir, kind.targetFileName)

    /** Decompresses new files from the ADB drop folder. Slow: never call on the main thread. */
    fun syncFromExternalDropDir(): Int = synchronized(FILE_LOCK) {
        val ext = externalDropDir ?: return@synchronized 0
        var imported = 0
        val files = ext.listFiles() ?: return@synchronized 0
        for (f in files) {
            if (!f.isFile) continue
            val kind = classifyFileName(f.name) ?: continue
            val dest = getFile(kind)
            if (dest.exists() && dest.length() > 0 && dest.lastModified() >= f.lastModified()) continue
            val isGz = f.name.lowercase().endsWith(".gz")
            try {
                FileInputStream(f).use { input ->
                    writeStreamAtomically(input, dest, isGz)
                }
                imported++
            } catch (e: Exception) {
                // A truncated or half-pushed file must not crash the app; the next scan retries it.
                Log.w("ModelManager", "Could not import ${f.name}", e)
            }
        }
        imported
    }

    fun getStatus(): ModelStatus {
        fun sizeMb(kind: ModelKind): Float {
            val f = getFile(kind)
            return if (f.exists()) f.length() / (1024f * 1024f) else 0f
        }
        return ModelStatus(
            faReady = isReady(ModelKind.FA),
            faSizeMb = sizeMb(ModelKind.FA),
            enFaReady = isReady(ModelKind.EN_FA),
            enFaSizeMb = sizeMb(ModelKind.EN_FA),
            vadReady = isReady(ModelKind.VAD),
            vadSizeMb = sizeMb(ModelKind.VAD),
            lidReady = isReady(ModelKind.LID),
            lidSizeMb = sizeMb(ModelKind.LID),
            externalDropPath = externalDropDir?.absolutePath
                ?: "/sdcard/Android/data/${context.packageName}/files/models/"
        )
    }

    fun isReady(kind: ModelKind): Boolean {
        val f = getFile(kind)
        return f.exists() && f.length() > 1024L
    }

    fun resolveAsrModel(mode: VoiceMode): Pair<File, String>? {
        val faFile = getFile(ModelKind.FA)
        val enFaFile = getFile(ModelKind.EN_FA)
        return when (mode) {
            VoiceMode.FA -> {
                when {
                    faFile.exists() && faFile.length() > 1024L -> faFile to "fa"
                    enFaFile.exists() && enFaFile.length() > 1024L -> enFaFile to "fa"
                    else -> null
                }
            }
            VoiceMode.EN_FA -> {
                when {
                    enFaFile.exists() && enFaFile.length() > 1024L -> enFaFile to getBilingualLang()
                    else -> null
                }
            }
        }
    }

    fun getActiveMode(): VoiceMode =
        VoiceMode.fromPref(prefs.getString(KEY_MODE, VoiceMode.FA.prefValue))

    fun setActiveMode(mode: VoiceMode) {
        prefs.edit().putString(KEY_MODE, mode.prefValue).apply()
    }

    /** When EN+FA mode is selected without tinylid.bin, tracks whether user wants "fa" or "en". */
    fun getBilingualLang(): String =
        prefs.getString(KEY_BILINGUAL_LANG, "fa") ?: "fa"

    fun setBilingualLang(lang: String) {
        val normalized = if (lang == "en") "en" else "fa"
        prefs.edit().putString(KEY_BILINGUAL_LANG, normalized).apply()
    }

    /**
     * Imports a user-selected file (either compressed .gz or uncompressed) into internal storage.
     * Automatically detects the model kind from the filename if [expectedKind] is null.
     */
    fun importFromUri(uri: Uri, expectedKind: ModelKind? = null): Result<ModelKind> {
        return runCatching {
            val fileName = queryDisplayName(uri) ?: error("نام فایل قابل خواندن نیست")
            val kind = expectedKind ?: classifyFileName(fileName)
                ?: error("نوع فایل شناسایی نشد: $fileName")
            val isGzipped = fileName.lowercase().endsWith(".gz")
            val dest = getFile(kind)

            context.contentResolver.openInputStream(uri)?.use { input ->
                writeStreamAtomically(input, dest, isGzipped)
            } ?: error("باز کردن فایل ناموفق بود")

            if (!dest.exists() || dest.length() < 1024L) {
                dest.delete()
                error("فایل خروجی خالی یا ناقص است")
            }
            kind
        }
    }

    fun deleteModel(kind: ModelKind): Boolean {
        val f = getFile(kind)
        return if (f.exists()) f.delete() else true
    }

    private fun writeStreamAtomically(rawInput: java.io.InputStream, dest: File, isGzip: Boolean) = synchronized(FILE_LOCK) {
        val tmp = File(dest.parentFile, "${dest.name}.tmp")
        try {
            val source = BufferedInputStream(rawInput, 64 * 1024)
            val stream = if (isGzip) GZIPInputStream(source, 64 * 1024) else source
            stream.use { input ->
                BufferedOutputStream(FileOutputStream(tmp), 64 * 1024).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                }
            }
            // rename() replaces dest atomically, so the old model stays usable until this succeeds.
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    private fun classifyFileName(name: String): ModelKind? {
        val lower = name.lowercase()
        return when {
            lower.contains("en-fa") && (lower.endsWith(".tzf") || lower.endsWith(".tzf.gz")) -> ModelKind.EN_FA
            (lower == "fa.tzf" || lower == "fa.tzf.gz" || lower.endsWith("/fa.tzf.gz") || lower.startsWith("fa.") && lower.contains("tzf")) -> ModelKind.FA
            lower.contains("silero") || lower.endsWith(".onnx") || lower.endsWith(".onnx.gz") -> ModelKind.VAD
            lower.contains("tinylid") || lower.endsWith(".bin") || lower.endsWith(".bin.gz") -> ModelKind.LID
            else -> null
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return cursor.getString(idx)
            }
        }
        return uri.lastPathSegment
    }

    companion object {
        private val FILE_LOCK = Any()
        private const val PREFS_NAME = "tinyasr_keyboard_prefs"
        private const val KEY_MODE = "voice_mode"
        private const val KEY_BILINGUAL_LANG = "bilingual_lang"
    }
}
