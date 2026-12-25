package ir.tinyasr.keyboard

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Loads bundled built-in glossary rules from assets/default_glossary.json,
 * merges user custom rules and toggle preferences from SharedPreferences,
 * and caches a compiled GlossaryEngine instance for low-latency dictation.
 *
 * Disabled by default so ordinary Persian dictation (e.g. "زیپ کیفم", "اندروید")
 * is never unexpectedly rewritten unless the user opts in.
 */
class GlossaryStore(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile
    private var cachedEngine: GlossaryEngine? = null

    val builtInMedical: List<GlossaryRule> by lazy { loadBuiltInCategory("medical") }
    val builtInTech: List<GlossaryRule> by lazy { loadBuiltInCategory("tech") }

    fun isEnabled(): Boolean = prefs.getBoolean(KEY_ENABLED, false)

    fun setEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
        invalidateCache()
    }

    fun isMedicalEnabled(): Boolean = prefs.getBoolean(KEY_MEDICAL_ENABLED, true)

    fun setMedicalEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_MEDICAL_ENABLED, enabled).apply()
        invalidateCache()
    }

    fun isTechEnabled(): Boolean = prefs.getBoolean(KEY_TECH_ENABLED, false)

    fun setTechEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_TECH_ENABLED, enabled).apply()
        invalidateCache()
    }

    fun getCustomRules(): List<GlossaryRule> {
        val raw = prefs.getString(KEY_CUSTOM_RULES, "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val src = obj.optString("source", "").trim()
                    val dst = obj.optString("target", "").trim()
                    if (src.isNotEmpty() && dst.isNotEmpty()) {
                        add(GlossaryRule(src, dst, "custom"))
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun addCustomRule(source: String, target: String): Boolean {
        val cleanSource = source.trim()
        val cleanTarget = target.trim()
        if (cleanSource.isEmpty() || cleanTarget.isEmpty()) return false

        val normNew = GlossaryEngine.normalizeForMatching(cleanSource).text
        if (normNew.isEmpty()) return false

        val updated = getCustomRules()
            .filterNot { GlossaryEngine.normalizeForMatching(it.source).text == normNew }
            .toMutableList()
        updated.add(GlossaryRule(cleanSource, cleanTarget, "custom"))
        saveCustomRules(updated)
        return true
    }

    fun deleteCustomRule(source: String): Boolean {
        val normTarget = GlossaryEngine.normalizeForMatching(source).text
        val current = getCustomRules()
        val updated = current.filterNot { GlossaryEngine.normalizeForMatching(it.source).text == normTarget }
        if (updated.size == current.size) return false
        saveCustomRules(updated)
        return true
    }

    fun resetToDefaults() {
        prefs.edit()
            .putBoolean(KEY_ENABLED, false)
            .putBoolean(KEY_MEDICAL_ENABLED, true)
            .putBoolean(KEY_TECH_ENABLED, false)
            .putString(KEY_CUSTOM_RULES, "[]")
            .apply()
        invalidateCache()
    }

    fun getEngine(): GlossaryEngine {
        val existing = cachedEngine
        if (existing != null) return existing

        val active = ArrayList<GlossaryRule>(builtInMedical.size + builtInTech.size + 16)
        if (isMedicalEnabled()) active.addAll(builtInMedical)
        if (isTechEnabled()) active.addAll(builtInTech)
        active.addAll(getCustomRules())

        val compiled = GlossaryEngine(active)
        cachedEngine = compiled
        return compiled
    }

    fun invalidateCache() {
        cachedEngine = null
    }

    fun apply(text: String): String {
        if (!isEnabled() || text.isEmpty()) return text
        return getEngine().apply(text)
    }

    private fun saveCustomRules(rules: List<GlossaryRule>) {
        val arr = JSONArray()
        for (rule in rules) {
            arr.put(JSONObject().apply {
                put("source", rule.source)
                put("target", rule.target)
            })
        }
        prefs.edit().putString(KEY_CUSTOM_RULES, arr.toString()).apply()
        invalidateCache()
    }

    private fun loadBuiltInCategory(category: String): List<GlossaryRule> {
        return try {
            val raw = context.assets.open(ASSET_FILE).bufferedReader(Charsets.UTF_8).use { it.readText() }
            val root = JSONObject(raw)
            val arr = root.optJSONArray(category) ?: return emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val src = obj.optString("source", "").trim()
                    val dst = obj.optString("target", "").trim()
                    if (src.isNotEmpty() && dst.isNotEmpty()) {
                        add(GlossaryRule(src, dst, category))
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    companion object {
        private const val ASSET_FILE = "default_glossary.json"
        private const val PREFS_NAME = "tinyasr_glossary_prefs"
        private const val KEY_ENABLED = "glossary_enabled_v2"
        private const val KEY_MEDICAL_ENABLED = "glossary_medical_enabled"
        private const val KEY_TECH_ENABLED = "glossary_tech_enabled_v2"
        private const val KEY_CUSTOM_RULES = "glossary_custom_rules"
    }
}
