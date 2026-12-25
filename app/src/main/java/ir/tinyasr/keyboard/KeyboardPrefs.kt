package ir.tinyasr.keyboard

import android.content.Context
import android.content.res.Configuration

/**
 * Lightweight SharedPreferences store for keyboard UI preferences.
 * Uses its own preference file so it never touches ModelManager or GlossaryStore data.
 */
class KeyboardPrefs(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var typingLang: String
        get() = prefs.getString(KEY_LANG, "fa") ?: "fa"
        set(value) {
            prefs.edit().putString(KEY_LANG, if (value == "en") "en" else "fa").apply()
        }

    var themeId: String
        get() = prefs.getString(KEY_THEME_ID, "eboard") ?: "eboard"
        set(value) {
            prefs.edit().putString(KEY_THEME_ID, value).apply()
        }

    var isDark: Boolean
        get() {
            if (prefs.contains(KEY_IS_DARK)) {
                return prefs.getBoolean(KEY_IS_DARK, false)
            }
            val uiMode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            return uiMode == Configuration.UI_MODE_NIGHT_YES
        }
        set(value) {
            prefs.edit().putBoolean(KEY_IS_DARK, value).apply()
        }

    var heightDp: Int
        get() = prefs.getInt(KEY_HEIGHT_DP, DEFAULT_HEIGHT_DP).coerceIn(MIN_HEIGHT_DP, MAX_HEIGHT_DP)
        set(value) {
            prefs.edit().putInt(KEY_HEIGHT_DP, value.coerceIn(MIN_HEIGHT_DP, MAX_HEIGHT_DP)).apply()
        }

    init {
        // One-time migration to the Eboard reference design.
        if (!prefs.getBoolean(KEY_EBOARD_MIGRATED, false)) {
            prefs.edit()
                .putString(KEY_THEME_ID, "eboard")
                .putBoolean(KEY_IS_DARK, true)
                .putBoolean(KEY_EBOARD_MIGRATED, true)
                .apply()
        }
    }

    fun resolveThemeColors(): ThemeColors {
        val preset = KeyboardData.presets.firstOrNull { it.id == themeId }
            ?: KeyboardData.presets.first()
        return if (isDark) preset.dark else preset.light
    }

    fun resetTheme() {
        prefs.edit()
            .putString(KEY_THEME_ID, "eboard")
            .putInt(KEY_HEIGHT_DP, DEFAULT_HEIGHT_DP)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "tinyasr_keyboard_ui_prefs"
        private const val KEY_LANG = "typing_lang"
        private const val KEY_THEME_ID = "theme_id"
        private const val KEY_IS_DARK = "is_dark"
        private const val KEY_HEIGHT_DP = "height_dp"
        private const val KEY_EBOARD_MIGRATED = "eboard_migrated_v130"

        const val MIN_HEIGHT_DP = 260
        const val MAX_HEIGHT_DP = 460
        const val DEFAULT_HEIGHT_DP = 328
    }
}
