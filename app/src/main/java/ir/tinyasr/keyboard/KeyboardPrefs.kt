package ir.tinyasr.keyboard

import android.content.Context
import android.content.res.Configuration
import org.json.JSONArray

/**
 * Lightweight SharedPreferences store for minimal keyboard preferences.
 * Supports two high-contrast themes (light/dark) following the system by default.
 */
class KeyboardPrefs(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var typingLang: String
        get() = prefs.getString(KEY_LANG, "fa") ?: "fa"
        set(value) {
            prefs.edit().putString(KEY_LANG, if (value == "en") "en" else "fa").apply()
        }

    /** "system", "light", or "dark" */
    var themeMode: String
        get() = prefs.getString(KEY_THEME_MODE, THEME_SYSTEM) ?: THEME_SYSTEM
        set(value) {
            val normalized = when (value) {
                THEME_LIGHT, THEME_DARK -> value
                else -> THEME_SYSTEM
            }
            prefs.edit().putString(KEY_THEME_MODE, normalized).apply()
        }

    val isDark: Boolean
        get() = when (themeMode) {
            THEME_LIGHT -> false
            THEME_DARK -> true
            else -> {
                val uiMode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
                uiMode == Configuration.UI_MODE_NIGHT_YES
            }
        }

    var heightDp: Int
        get() = prefs.getInt(KEY_HEIGHT_DP, DEFAULT_HEIGHT_DP).coerceIn(MIN_HEIGHT_DP, MAX_HEIGHT_DP)
        set(value) {
            prefs.edit().putInt(KEY_HEIGHT_DP, value.coerceIn(MIN_HEIGHT_DP, MAX_HEIGHT_DP)).apply()
        }

    var hapticEnabled: Boolean
        get() = prefs.getBoolean(KEY_HAPTIC, true)
        set(value) { prefs.edit().putBoolean(KEY_HAPTIC, value).apply() }

    var keyPreviewEnabled: Boolean
        get() = prefs.getBoolean(KEY_PREVIEW, true)
        set(value) { prefs.edit().putBoolean(KEY_PREVIEW, value).apply() }

    fun getRecentEmojis(): List<String> {
        val raw = prefs.getString(KEY_RECENT_EMOJIS, "") ?: ""
        if (raw.isEmpty()) return emptyList()
        return raw.split("\t").filter { it.isNotEmpty() }.take(24)
    }

    fun addRecentEmoji(emoji: String) {
        val list = getRecentEmojis().toMutableList()
        list.remove(emoji)
        list.add(0, emoji)
        prefs.edit().putString(KEY_RECENT_EMOJIS, list.take(24).joinToString("\t")).apply()
    }


    fun getClipboardHistory(): List<String> {
        val raw = prefs.getString(KEY_CLIPBOARD_HISTORY, "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val item = arr.optString(i, "")
                    if (item.isNotEmpty()) add(item)
                }
            }.take(MAX_CLIPBOARD_ITEMS)
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun addClipboardItem(text: String) {
        val trimmed = text.take(MAX_CLIPBOARD_CHARS)
        if (trimmed.isBlank()) return
        val list = getClipboardHistory().toMutableList()
        list.removeAll { it == trimmed }
        list.add(0, trimmed)
        saveClipboardHistory(list.take(MAX_CLIPBOARD_ITEMS))
    }

    fun removeClipboardItem(index: Int) {
        val list = getClipboardHistory().toMutableList()
        if (index in list.indices) {
            list.removeAt(index)
            saveClipboardHistory(list)
        }
    }

    fun clearClipboardHistory() {
        prefs.edit().remove(KEY_CLIPBOARD_HISTORY).apply()
    }

    private fun saveClipboardHistory(items: List<String>) {
        val arr = JSONArray()
        for (item in items) arr.put(item)
        prefs.edit().putString(KEY_CLIPBOARD_HISTORY, arr.toString()).apply()
    }

    fun resolveThemeColors(): ThemeColors =
        if (isDark) KeyboardData.darkTheme else KeyboardData.lightTheme

    companion object {
        private const val PREFS_NAME = "tinyasr_keyboard_ui_prefs"
        private const val KEY_LANG = "typing_lang"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_HEIGHT_DP = "height_dp"
        private const val KEY_RECENT_EMOJIS = "recent_emojis"
        private const val KEY_HAPTIC = "haptic_enabled"
        private const val KEY_PREVIEW = "key_preview_enabled"
        private const val KEY_CLIPBOARD_HISTORY = "clipboard_history"

        const val MAX_CLIPBOARD_ITEMS = 5
        const val MAX_CLIPBOARD_CHARS = 2000

        const val THEME_SYSTEM = "system"
        const val THEME_LIGHT = "light"
        const val THEME_DARK = "dark"

        const val MIN_HEIGHT_DP = 240
        const val MAX_HEIGHT_DP = 400
        const val DEFAULT_HEIGHT_DP = 296
        const val LANDSCAPE_HEIGHT_DP = 176
    }
}
