package ir.tinyasr.keyboard

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class SettingsActivity : AppCompatActivity() {

    private lateinit var modelManager: ModelManager
    private lateinit var glossaryStore: GlossaryStore
    private lateinit var kbPrefs: KeyboardPrefs
    private var pendingKind: ModelKind? = null
    private var suppressSwitchCallbacks = false

    private lateinit var txtMicStatus: TextView
    private lateinit var txtEnableStatus: TextView
    private lateinit var txtSelectStatus: TextView
    private lateinit var txtFaStatus: TextView
    private lateinit var txtEnFaStatus: TextView
    private lateinit var txtVadStatus: TextView
    private lateinit var txtLidStatus: TextView
    private lateinit var txtDropPath: TextView
    private lateinit var progressImport: ProgressBar

    private lateinit var switchMaster: MaterialSwitch
    private lateinit var switchMedical: MaterialSwitch
    private lateinit var switchTech: MaterialSwitch
    private lateinit var txtGlossarySummary: TextView
    private lateinit var containerCustomRules: LinearLayout

    private lateinit var btnThemeSystem: MaterialButton
    private lateinit var btnThemeLight: MaterialButton
    private lateinit var btnThemeDark: MaterialButton

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            Toast.makeText(this, getString(R.string.toast_mic_granted), Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, getString(R.string.toast_mic_denied), Toast.LENGTH_LONG).show()
        }
        refreshSetupSteps()
    }

    private val openModelLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) {
            pendingKind = null
            return@registerForActivityResult
        }
        val expected = pendingKind
        pendingKind = null
        importModel(uri, expected)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        kbPrefs = KeyboardPrefs(this)
        applyNightMode(kbPrefs.themeMode)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        modelManager = ModelManager(this)
        glossaryStore = GlossaryStore(this)

        txtMicStatus = findViewById(R.id.txt_mic_status)
        txtEnableStatus = findViewById(R.id.txt_enable_status)
        txtSelectStatus = findViewById(R.id.txt_select_status)
        txtFaStatus = findViewById(R.id.txt_fa_status)
        txtEnFaStatus = findViewById(R.id.txt_en_fa_status)
        txtVadStatus = findViewById(R.id.txt_vad_status)
        txtLidStatus = findViewById(R.id.txt_lid_status)
        txtDropPath = findViewById(R.id.txt_drop_path)
        progressImport = findViewById(R.id.progress_import)

        switchMaster = findViewById(R.id.switch_glossary_master)
        switchMedical = findViewById(R.id.switch_glossary_medical)
        switchTech = findViewById(R.id.switch_glossary_tech)
        txtGlossarySummary = findViewById(R.id.txt_glossary_summary)
        containerCustomRules = findViewById(R.id.container_custom_rules)

        btnThemeSystem = findViewById(R.id.btn_theme_system)
        btnThemeLight = findViewById(R.id.btn_theme_light)
        btnThemeDark = findViewById(R.id.btn_theme_dark)

        // Setup checklist buttons
        findViewById<MaterialButton>(R.id.btn_grant_mic).setOnClickListener {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
        findViewById<MaterialButton>(R.id.btn_enable_ime).setOnClickListener {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        }
        findViewById<MaterialButton>(R.id.btn_pick_ime).setOnClickListener {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showInputMethodPicker()
        }

        // Theme selector
        btnThemeSystem.setOnClickListener { setThemeMode(KeyboardPrefs.THEME_SYSTEM) }
        btnThemeLight.setOnClickListener { setThemeMode(KeyboardPrefs.THEME_LIGHT) }
        btnThemeDark.setOnClickListener { setThemeMode(KeyboardPrefs.THEME_DARK) }

        val switchHaptic = findViewById<MaterialSwitch>(R.id.switch_haptic)
        val switchPreview = findViewById<MaterialSwitch>(R.id.switch_key_preview)
        switchHaptic.isChecked = kbPrefs.hapticEnabled
        switchPreview.isChecked = kbPrefs.keyPreviewEnabled
        switchHaptic.setOnCheckedChangeListener { _, isChecked -> kbPrefs.hapticEnabled = isChecked }
        switchPreview.setOnCheckedChangeListener { _, isChecked -> kbPrefs.keyPreviewEnabled = isChecked }

        findViewById<MaterialButton>(R.id.btn_clear_user_dict).setOnClickListener {
            val prefs = getSharedPreferences(SuggestionEngine.USER_DICT_PREFS, MODE_PRIVATE)
            val nextVer = prefs.getInt(SuggestionEngine.KEY_DICT_VERSION, 0) + 1
            prefs.edit().clear().putInt(SuggestionEngine.KEY_DICT_VERSION, nextVer).apply()
            Toast.makeText(this, R.string.toast_user_dict_cleared, Toast.LENGTH_SHORT).show()
        }

        // Glossary controls (guarded against programmatic updates in onResume)
        switchMaster.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchCallbacks) return@setOnCheckedChangeListener
            glossaryStore.setEnabled(isChecked)
            switchMedical.isEnabled = isChecked
            switchTech.isEnabled = isChecked
            refreshGlossarySummary()
        }
        switchMedical.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchCallbacks) return@setOnCheckedChangeListener
            glossaryStore.setMedicalEnabled(isChecked)
            refreshGlossarySummary()
        }
        switchTech.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchCallbacks) return@setOnCheckedChangeListener
            glossaryStore.setTechEnabled(isChecked)
            refreshGlossarySummary()
        }
        findViewById<MaterialButton>(R.id.btn_add_rule).setOnClickListener {
            showAddRuleDialog()
        }
        findViewById<MaterialButton>(R.id.btn_view_builtins).setOnClickListener {
            showBuiltInRulesDialog()
        }
        findViewById<MaterialButton>(R.id.btn_reset_glossary).setOnClickListener {
            showResetGlossaryDialog()
        }

        // Model import buttons
        findViewById<MaterialButton>(R.id.btn_import_fa).setOnClickListener {
            launchPicker(ModelKind.FA)
        }
        findViewById<MaterialButton>(R.id.btn_import_en_fa).setOnClickListener {
            launchPicker(ModelKind.EN_FA)
        }
        findViewById<MaterialButton>(R.id.btn_import_vad).setOnClickListener {
            launchPicker(ModelKind.VAD)
        }
        findViewById<MaterialButton>(R.id.btn_import_lid).setOnClickListener {
            launchPicker(ModelKind.LID)
        }
        findViewById<MaterialButton>(R.id.btn_scan_folder).setOnClickListener {
            refreshStatus(showImportedToast = true)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshSetupSteps()
        refreshThemeButtons()
        refreshGlossaryUi()
        refreshStatus()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            // Re-check default IME right after the system picker closes
            refreshSetupSteps()
        }
    }

    private fun setThemeMode(mode: String) {
        kbPrefs.themeMode = mode
        refreshThemeButtons()
        applyNightMode(mode)
    }

    private fun applyNightMode(mode: String) {
        val target = when (mode) {
            KeyboardPrefs.THEME_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
            KeyboardPrefs.THEME_DARK -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        if (AppCompatDelegate.getDefaultNightMode() != target) {
            AppCompatDelegate.setDefaultNightMode(target)
        }
    }

    private fun refreshThemeButtons() {
        val mode = kbPrefs.themeMode
        val activeColor = ContextCompat.getColor(this, R.color.accent_primary)
        val inactiveColor = ContextCompat.getColor(this, R.color.settings_text_secondary)

        fun style(btn: MaterialButton, selected: Boolean) {
            btn.strokeColor = android.content.res.ColorStateList.valueOf(if (selected) activeColor else ContextCompat.getColor(this, R.color.card_stroke))
            btn.setTextColor(if (selected) activeColor else inactiveColor)
            btn.strokeWidth = if (selected) (2 * resources.displayMetrics.density).toInt() else (1 * resources.displayMetrics.density).toInt()
        }
        style(btnThemeSystem, mode == KeyboardPrefs.THEME_SYSTEM)
        style(btnThemeLight, mode == KeyboardPrefs.THEME_LIGHT)
        style(btnThemeDark, mode == KeyboardPrefs.THEME_DARK)
    }

    private fun refreshSetupSteps() {
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        bindStep(txtMicStatus, hasMic)

        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
        val isEnabled = imm?.enabledInputMethodList?.any { it.packageName == packageName } == true
        bindStep(txtEnableStatus, isEnabled)

        val defaultIme = try {
            Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) ?: ""
        } catch (_: Exception) {
            ""
        }
        val isSelected = defaultIme.startsWith("$packageName/")
        bindStep(txtSelectStatus, isSelected)
    }

    private fun bindStep(view: TextView, ok: Boolean) {
        view.text = if (ok) getString(R.string.perm_granted) else getString(R.string.perm_missing)
        view.setTextColor(
            ContextCompat.getColor(this, if (ok) R.color.status_ok else R.color.status_warn)
        )
    }

    private fun refreshGlossaryUi() {
        suppressSwitchCallbacks = true
        try {
            val master = glossaryStore.isEnabled()
            switchMaster.isChecked = master
            switchMedical.isChecked = glossaryStore.isMedicalEnabled()
            switchTech.isChecked = glossaryStore.isTechEnabled()
            switchMedical.isEnabled = master
            switchTech.isEnabled = master
        } finally {
            suppressSwitchCallbacks = false
        }

        refreshGlossarySummary()
        renderCustomRules()
    }

    private fun refreshGlossarySummary() {
        val medCount = glossaryStore.builtInMedical.size
        val techCount = glossaryStore.builtInTech.size
        val customCount = glossaryStore.getCustomRules().size
        val activeCount = if (glossaryStore.isEnabled()) glossaryStore.getEngine().ruleCount else 0
        txtGlossarySummary.text =
            "پزشکی: $medCount قانون • تکنولوژی: $techCount قانون • سفارشی: $customCount • فعال: $activeCount"
    }

    private fun renderCustomRules() {
        containerCustomRules.removeAllViews()
        val rules = glossaryStore.getCustomRules()
        if (rules.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = getString(R.string.glossary_custom_empty)
                setTextColor(ContextCompat.getColor(context, R.color.settings_text_secondary))
                textSize = 12f
                setPadding(0, 8, 0, 8)
            }
            containerCustomRules.addView(emptyTv)
            return
        }

        for (rule in rules) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 6, 0, 6)
            }
            val label = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                text = "${rule.source}  →  ${rule.target}"
                setTextColor(ContextCompat.getColor(context, R.color.settings_text_primary))
                textSize = 13f
            }
            val deleteBtn = MaterialButton(
                this,
                null,
                com.google.android.material.R.attr.borderlessButtonStyle
            ).apply {
                text = getString(R.string.btn_delete)
                textSize = 11f
                setTextColor(ContextCompat.getColor(context, R.color.mic_recording))
                setOnClickListener {
                    glossaryStore.deleteCustomRule(rule.source)
                    refreshGlossarySummary()
                    renderCustomRules()
                }
            }
            row.addView(label)
            row.addView(deleteBtn)
            containerCustomRules.addView(row)
        }
    }

    private fun showAddRuleDialog() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val inputSource = EditText(this).apply {
            hint = getString(R.string.hint_rule_source)
            textDirection = View.TEXT_DIRECTION_RTL
        }
        val inputTarget = EditText(this).apply {
            hint = getString(R.string.hint_rule_target)
            textDirection = View.TEXT_DIRECTION_LTR
        }
        layout.addView(inputSource)
        layout.addView(inputTarget)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_add_rule_title)
            .setView(layout)
            .setPositiveButton(R.string.btn_save) { _, _ ->
                val ok = glossaryStore.addCustomRule(
                    inputSource.text.toString(),
                    inputTarget.text.toString()
                )
                if (ok) {
                    Toast.makeText(this, R.string.toast_rule_added, Toast.LENGTH_SHORT).show()
                    refreshGlossarySummary()
                    renderCustomRules()
                } else {
                    Toast.makeText(this, R.string.toast_rule_invalid, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showBuiltInRulesDialog() {
        val sb = StringBuilder()
        sb.appendLine("— پزشکی (${glossaryStore.builtInMedical.size}) —")
        for (r in glossaryStore.builtInMedical) {
            sb.appendLine("${r.source}  →  ${r.target}")
        }
        sb.appendLine()
        sb.appendLine("— تکنولوژی و روزمره (${glossaryStore.builtInTech.size}) —")
        for (r in glossaryStore.builtInTech) {
            sb.appendLine("${r.source}  →  ${r.target}")
        }

        val pad = (16 * resources.displayMetrics.density).toInt()
        val tv = TextView(this).apply {
            text = sb.toString().trim()
            setTextColor(ContextCompat.getColor(context, R.color.settings_text_primary))
            textSize = 13f
            setPadding(pad, pad / 2, pad, pad)
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(this).apply { addView(tv) }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_builtins_title)
            .setView(scroll)
            .setPositiveButton(R.string.btn_close, null)
            .show()
    }

    private fun showResetGlossaryDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_reset_title)
            .setMessage(R.string.dialog_reset_message)
            .setPositiveButton(R.string.btn_reset_glossary) { _, _ ->
                glossaryStore.resetToDefaults()
                refreshGlossaryUi()
                Toast.makeText(this, R.string.toast_glossary_reset, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun launchPicker(kind: ModelKind) {
        pendingKind = kind
        openModelLauncher.launch(arrayOf("*/*"))
    }

    private fun importModel(uri: android.net.Uri, expectedKind: ModelKind?) {
        progressImport.visibility = View.VISIBLE
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                modelManager.importFromUri(uri, expectedKind)
            }
            progressImport.visibility = View.GONE
            result.onSuccess { kind ->
                Toast.makeText(
                    this@SettingsActivity,
                    getString(R.string.toast_import_ok, kind.displayName),
                    Toast.LENGTH_SHORT
                ).show()
                refreshStatus()
            }.onFailure { err ->
                Toast.makeText(
                    this@SettingsActivity,
                    getString(R.string.toast_import_err, err.message ?: "خطای ناشناخته"),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun refreshStatus(showImportedToast: Boolean = false) {
        lifecycleScope.launch {
            val importedCount = withContext(Dispatchers.IO) { modelManager.syncFromExternalDropDir() }
            val status = withContext(Dispatchers.IO) { modelManager.getStatus() }

            bindModelRow(txtFaStatus, status.faReady, status.faSizeMb, required = false)
            bindModelRow(txtEnFaStatus, status.enFaReady, status.enFaSizeMb, required = false)
            bindModelRow(txtVadStatus, status.vadReady, status.vadSizeMb, required = true)
            bindModelRow(txtLidStatus, status.lidReady, status.lidSizeMb, required = false, optional = true)
            txtDropPath.text = status.externalDropPath

            if (showImportedToast) {
                val msg = if (importedCount > 0) {
                    getString(R.string.toast_scan_imported, importedCount)
                } else {
                    getString(R.string.toast_scan_none)
                }
                Toast.makeText(this@SettingsActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun bindModelRow(
        view: TextView,
        ready: Boolean,
        sizeMb: Float,
        required: Boolean,
        optional: Boolean = false
    ) {
        if (ready) {
            view.text = String.format(Locale.US, "آماده (%.1f MB)", sizeMb)
            view.setTextColor(ContextCompat.getColor(this, R.color.status_ok))
        } else {
            view.text = when {
                required -> "ضروری — نصب نشده"
                optional -> "اختیاری — نصب نشده"
                else -> "نصب نشده"
            }
            view.setTextColor(
                ContextCompat.getColor(this, if (required) R.color.status_warn else R.color.settings_text_secondary)
            )
        }
    }
}
