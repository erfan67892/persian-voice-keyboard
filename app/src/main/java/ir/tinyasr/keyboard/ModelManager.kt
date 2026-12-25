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

enum class ModelKind(val targetFileName: String, val displayName: String, val minValidBytes: Long) {
    FA("fa.tzf", "مدل فارسی (fa.tzf)", 1_000_000L),
    EN_FA("en-fa.tzf", "مدل دوزبانه (en-fa.tzf)", 1_000_000L),
    VAD("silero_vad.onnx", "تشخیص گفتار (silero_vad.onnx)", 100_000L),
    LID("tinylid.bin", "تشخیص خودکار زبان (tinylid.bin)", 100_000L)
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
 * Validates temporary decompressed files before atomically replacing existing models
 * so importing a corrupt or wrong file never destroys a working installation.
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
            if (dest.exists() && dest.length() >= kind.minValidBytes && dest.lastModified() >= f.lastModified()) continue
            val isGz = f.name.lowercase().endsWith(".gz")
            try {
                FileInputStream(f).use { input ->
                    writeStreamAtomically(input, dest, isGz, kind)
                }
                imported++
            } catch (e: Exception) {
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
        return f.exists() && f.length() >= kind.minValidBytes
    }

    fun resolveAsrModel(mode: VoiceMode): Pair<File, String>? {
        val faFile = getFile(ModelKind.FA)
        val enFaFile = getFile(ModelKind.EN_FA)
        val faOk = faFile.exists() && faFile.length() >= ModelKind.FA.minValidBytes
        val enFaOk = enFaFile.exists() && enFaFile.length() >= ModelKind.EN_FA.minValidBytes
        return when (mode) {
            VoiceMode.FA -> {
                when {
                    faOk -> faFile to "fa"
                    enFaOk -> enFaFile to "fa"
                    else -> null
                }
            }
            VoiceMode.EN_FA -> {
                when {
                    enFaOk -> enFaFile to getBilingualLang()
                    // Graceful fallback: never show "model missing" when Persian model is ready
                    faOk -> faFile to "fa"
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

    fun getBilingualLang(): String =
        prefs.getString(KEY_BILINGUAL_LANG, "fa") ?: "fa"

    fun setBilingualLang(lang: String) {
        val normalized = if (lang == "en") "en" else "fa"
        prefs.edit().putString(KEY_BILINGUAL_LANG, normalized).apply()
    }

    fun importFromUri(uri: Uri, expectedKind: ModelKind? = null): Result<ModelKind> {
        return runCatching {
            val fileName = queryDisplayName(uri) ?: error("نام فایل قابل خواندن نیست")
            val kind = expectedKind ?: classifyFileName(fileName)
                ?: error("نوع فایل شناسایی نشد: $fileName")
            val detectedKind = classifyFileName(fileName)
            if (expectedKind != null && detectedKind != null && detectedKind != expectedKind) {
                error("این فایل مربوط به «${detectedKind.displayName}» است، نه «${expectedKind.displayName}»")
            }
            val isGzipped = fileName.lowercase().endsWith(".gz")
            val dest = getFile(kind)

            context.contentResolver.openInputStream(uri)?.use { input ->
                writeStreamAtomically(input, dest, isGzipped, kind)
            } ?: error("باز کردن فایل ناموفق بود")

            kind
        }
    }

    fun deleteModel(kind: ModelKind): Boolean {
        val f = getFile(kind)
        return if (f.exists()) f.delete() else true
    }

    private fun writeStreamAtomically(
        rawInput: java.io.InputStream,
        dest: File,
        isGzip: Boolean,
        kind: ModelKind
    ) = synchronized(FILE_LOCK) {
        val tmp = File(dest.parentFile, "${dest.name}.tmp")
        try {
            val buffered = BufferedInputStream(rawInput, 64 * 1024)
            // Peek first 2 bytes to detect accidental gzip or HTML error pages
            buffered.mark(64)
            val head = ByteArray(16)
            val headRead = buffered.read(head)
            buffered.reset()
            if (headRead <= 0) error("فایل انتخاب‌شده خالی است")

            val hasGzipMagic = headRead >= 2 &&
                (head[0].toInt() and 0xFF) == 0x1F &&
                (head[1].toInt() and 0xFF) == 0x8B
            val looksLikeHtml = String(head, 0, minOf(headRead, 16), Charsets.ISO_8859_1)
                .trimStart().let { it.startsWith("<!", true) || it.startsWith("<html", true) }
            if (looksLikeHtml) {
                error("فایل انتخاب‌شده یک صفحه وب (HTML) است، نه فایل مدل")
            }
            if (isGzip && !hasGzipMagic) {
                error("فایل فشرده .gz معتبر نیست")
            }

            val stream = if (isGzip || hasGzipMagic) GZIPInputStream(buffered, 64 * 1024) else buffered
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

            validateTempFile(tmp, kind)

            // Replace dest only after full validation succeeds.
            if (!tmp.renameTo(dest)) {
                val backup = File(dest.parentFile, "${dest.name}.bak")
                if (dest.exists()) dest.renameTo(backup)
                try {
                    tmp.copyTo(dest, overwrite = true)
                    backup.delete()
                } catch (e: Exception) {
                    if (backup.exists()) backup.renameTo(dest)
                    throw e
                } finally {
                    tmp.delete()
                }
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    private fun validateTempFile(tmp: File, kind: ModelKind) {
        if (!tmp.exists() || tmp.length() < kind.minValidBytes) {
            error("حجم فایل مدل نامعتبر یا ناقص است (${tmp.length() / 1024} KB)")
        }
        FileInputStream(tmp).use { fis ->
            val magic = ByteArray(16)
            val n = fis.read(magic)
            if (n < 4) error("ساختار فایل مدل نامعتبر است")
            val textPrefix = String(magic, 0, n, Charsets.ISO_8859_1).trimStart()
            if (textPrefix.startsWith("<!", true) || textPrefix.startsWith("<html", true)) {
                error("محتوای فایل نامعتبر است (HTML)")
            }
            val isStillGzip = (magic[0].toInt() and 0xFF) == 0x1F && (magic[1].toInt() and 0xFF) == 0x8B
            if (isStillGzip) {
                error("فایل پس از استخراج هنوز فشرده است")
            }
            val isZip = magic[0] == 'P'.code.toByte() && magic[1] == 'K'.code.toByte()
            if (isZip) {
                error("فایل انتخاب‌شده یک آرشیو ZIP است، نه فایل مدل")
            }
        }
    }

    private fun classifyFileName(name: String): ModelKind? {
        val lower = name.lowercase()
        return when {
            lower.contains("en-fa") && (lower.endsWith(".tzf") || lower.endsWith(".tzf.gz")) -> ModelKind.EN_FA
            (lower == "fa.tzf" || lower == "fa.tzf.gz" || lower.endsWith("/fa.tzf.gz") ||
                (lower.startsWith("fa.") && lower.contains("tzf"))) -> ModelKind.FA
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
