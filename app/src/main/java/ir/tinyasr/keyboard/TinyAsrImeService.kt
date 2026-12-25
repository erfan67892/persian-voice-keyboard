package ir.tinyasr.keyboard

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.view.HapticFeedbackConstants
import android.widget.Toast
import android.graphics.drawable.StateListDrawable
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONArray
import java.io.File
import java.text.BreakIterator
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Minimal offline Persian & English keyboard + voice-typing InputMethodService
 * powered by TelegramMessenger/TinyASR (GPL-3.0-or-later) and FrequencyWords (CC BY-SA 4.0).
 */
class TinyAsrImeService : InputMethodService() {

    private lateinit var modelManager: ModelManager
    private lateinit var glossaryStore: GlossaryStore
    private lateinit var kbPrefs: KeyboardPrefs
    private lateinit var suggestionEngine: SuggestionEngine
    private var clipboardManager: ClipboardManager? = null
    private val clipChangedListener = ClipboardManager.OnPrimaryClipChangedListener {
        captureCurrentClip()
        if (kbPanel == KbPanel.CLIPBOARD) {
            mainHandler.post { rebuildKeyboardPanel() }
        }
    }

    private val audioRecorder = AudioRecorder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val asrExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "TinyAsr-Inference").apply { priority = Thread.MAX_PRIORITY }
    }

    // Native handles (accessed ONLY on asrExecutor)
    private var modelHandle: Long = 0L
    private var loadedModelPath: String? = null
    private var lidHandle: Long = 0L
    private var loadedLidPath: String? = null
    private var sessionHandle: Long = 0L

    // Auto language detection buffer (EN+FA + tinylid.bin), accessed ONLY on asrExecutor
    private var awaitingLid = false
    private val lidBuffer = FloatArray(LID_BUFFER_CAPACITY)
    private var lidCount = 0
    private var lidNextCheck = 0

    private class Dictation(val editorGeneration: Int, val fallbackLang: String) {
        val cancelled = AtomicBoolean(false)
    }

    // Recording & voice state (main thread)
    private var activeDictation: Dictation? = null
    private val isRecording: Boolean get() = activeDictation != null
    private var editorGeneration = 0
    private var hasComposingText = false
    private var currentMode: VoiceMode = VoiceMode.FA
    private var voiceStatusText: String = ""
    private var voiceStatusIsError: Boolean = false
    private var voiceStatusIsTransient: Boolean = false
    private var engineDictation: Dictation? = null

    // Keyboard state
    private enum class KbPanel { LETTERS, SYMBOLS, EMOJI, NUMERIC, CLIPBOARD }
    private enum class ShiftState { OFF, ON, CAPS }

    private var typingLang: String = "fa"
    private var kbPanel: KbPanel = KbPanel.LETTERS
    private var symbolsPage2: Boolean = false
    private var shiftState: ShiftState = ShiftState.OFF
    private var emojiCategoryIndex: Int = 0
    private var lastShiftTapMs: Long = 0L

    // Field attributes
    private var isNumericField = false
    private var isPasswordField = false
    private var isIncognitoField = false
    private var isEmailOrUriField = false
    private var enterImeAction = EditorInfo.IME_ACTION_NONE
    private var isMultiLineField = true

    // Cached letter & shift views for in-place Shift updates (no full rebuild)
    private data class LetterKeyBinding(val spec: KeySpec, val label: TextView, val isFa: Boolean)
    private val letterKeyBindings = mutableListOf<LetterKeyBinding>()
    private var shiftKeyIcon: ImageButton? = null

    // Multi-touch safe pending alt-key commit + active long-press timer
    private var pendingDownCommit: (() -> Unit)? = null
    private var activeLongPressRunnable: Runnable? = null

    // Suggestion & auto-correct state
    private var forceToolsVisible = false
    private var lastAutoSpaceFromSuggestion = false
    private var lastAutoCorrection: Pair<String, String>? = null // (original, replacement)
    private var currentAutoCorrectCandidate: String? = null
    private val suggestionLearnedFlags = mutableListOf<Boolean>()
    private var btnToolsToggle: TextView? = null

    // Repeat backspace & long-press popup
    private var bsRepeatRunnable: Runnable? = null
    private var bsRepeatActive = false
    private var altPopup: PopupWindow? = null
    private var altDismissRunnable: Runnable? = null
    private var micPulseAnimator: ObjectAnimator? = null
    private var statusClearRunnable: Runnable? = null

    // Root views
    private var rootFrame: FrameLayout? = null
    private var kbContainer: LinearLayout? = null
    private var topBarView: LinearLayout? = null
    private var toolbarActionsRow: LinearLayout? = null
    private var suggestionRow: LinearLayout? = null
    private val suggestionButtons = mutableListOf<TextView>()
    private var recordingStrip: LinearLayout? = null
    private var clipboardPreviewRow: LinearLayout? = null
    private var clipboardPreviewText: TextView? = null
    private var pendingClipboardValue: String? = null
    private var statusBanner: LinearLayout? = null
    private var statusBannerText: TextView? = null
    private var recordingStatusText: TextView? = null
    private var waveformView: WaveformView? = null
    private var btnMic: ImageButton? = null
    private var micModeBadge: TextView? = null
    private var btnEmojiToggle: ImageButton? = null
    private var panelContainer: FrameLayout? = null

    private var colors: ThemeColors = KeyboardData.lightTheme
    private var lastBottomInsetPx: Int = 0
    private var currentSuggestionsPrefix: String = ""
    private var currentBigramPrevWord: String = ""

    // =========================================================================
    // Lifecycle
    // =========================================================================

    override fun onCreate() {
        super.onCreate()
        modelManager = ModelManager(this)
        glossaryStore = GlossaryStore(this)
        kbPrefs = KeyboardPrefs(this)
        suggestionEngine = SuggestionEngine(this)
        suggestionEngine.preloadAsync()
        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        try {
            clipboardManager?.addPrimaryClipChangedListener(clipChangedListener)
        } catch (_: Exception) {
        }
        captureCurrentClip()
        currentMode = modelManager.getActiveMode()
        typingLang = kbPrefs.typingLang
        colors = kbPrefs.resolveThemeColors()
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onCreateInputView(): View {
        val frame = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            isSoundEffectsEnabled = false
        }
        rootFrame = frame

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            clipChildren = false
            clipToPadding = false
            setPadding(dp(2), 0, dp(2), dp(6) + lastBottomInsetPx)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                resolveKeyboardHeightPx()
            ).apply {
                gravity = Gravity.BOTTOM
            }
        }
        kbContainer = container
        frame.addView(container)

        ViewCompat.setOnApplyWindowInsetsListener(frame) { _, insets ->
            val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            lastBottomInsetPx = navBottom
            kbContainer?.setPadding(dp(2), 0, dp(2), dp(6) + navBottom)
            kbContainer?.layoutParams = kbContainer?.layoutParams?.apply {
                height = resolveKeyboardHeightPx() + navBottom
            }
            insets
        }

        // 1. Unified minimal top bar (Mic always fixed on left)
        val topBar = buildTopBar()
        topBarView = topBar
        container.addView(topBar)

        // 2. Optional error/warning banner (hidden during normal typing)
        val banner = buildStatusBanner()
        statusBanner = banner
        container.addView(banner)

        // 3. Main keyboard panel container
        val panel = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply {
                topMargin = dp(2)
            }
            clipChildren = false
            clipToPadding = false
        }
        panelContainer = panel
        container.addView(panel)

        applyThemeToChrome()
        rebuildKeyboardPanel()
        refreshTopBarMode()
        refreshUiState()
        return frame
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        inspectEditorInfo(attribute)
        if (restarting) hasComposingText = false else onEditorChanged()
    }

    override fun onFinishInput() {
        onEditorChanged()
        super.onFinishInput()
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        inspectEditorInfo(info)
        currentMode = modelManager.getActiveMode()
        typingLang = if (isPasswordField || isEmailOrUriField) "en" else kbPrefs.typingLang
        kbPanel = if (isNumericField) KbPanel.NUMERIC else KbPanel.LETTERS
        colors = kbPrefs.resolveThemeColors()
        glossaryStore.invalidateCache()
        pendingClipboardValue = null

        applyKeyboardHeight()
        applyThemeToChrome()
        rebuildKeyboardPanel()
        updateSuggestions()
        applyAutoCapIfNeeded()
        refreshTopBarMode()
        refreshUiState()
        captureCurrentClip()
        syncModelsInBackground()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        colors = kbPrefs.resolveThemeColors()
        applyKeyboardHeight()
        applyThemeToChrome()
        rebuildKeyboardPanel()
        refreshTopBarMode()
        refreshUiState()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        flushPendingDownCommit()
        stopBackspaceRepeat()
        dismissAltPopup()
        stopMicPulse()
        pendingClipboardValue = null
        if (isRecording) stopRecording()
        super.onFinishInputView(finishingInput)
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        if (!isRecording && kbPanel == KbPanel.LETTERS && !isPasswordField && !isNumericField) {
            updateSuggestions()
        }
    }

    override fun onDestroy() {
        flushPendingDownCommit()
        stopBackspaceRepeat()
        dismissAltPopup()
        stopMicPulse()
        cancelStatusAutoClear()
        stopRecording()
        try {
            clipboardManager?.removePrimaryClipChangedListener(clipChangedListener)
        } catch (_: Exception) {
        }
        suggestionEngine.shutdown()
        asrExecutor.execute {
            freeSessionInternal()
            freeModelInternal()
            freeLidInternal()
        }
        asrExecutor.shutdown()
        super.onDestroy()
    }

    private fun inspectEditorInfo(info: EditorInfo?) {
        val inputType = info?.inputType ?: 0
        val typeClass = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        val imeOptions = info?.imeOptions ?: 0

        isNumericField = typeClass == InputType.TYPE_CLASS_NUMBER ||
            typeClass == InputType.TYPE_CLASS_PHONE ||
            typeClass == InputType.TYPE_CLASS_DATETIME

        isPasswordField = (typeClass == InputType.TYPE_CLASS_TEXT && (
            variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            )) || (typeClass == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)

        isEmailOrUriField = typeClass == InputType.TYPE_CLASS_TEXT && (
            variation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS ||
                variation == InputType.TYPE_TEXT_VARIATION_URI
            )

        isIncognitoField = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            (imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0

        isMultiLineField = (inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0
        enterImeAction = imeOptions and EditorInfo.IME_MASK_ACTION
    }

    private fun onEditorChanged() {
        flushPendingDownCommit()
        if (isRecording) stopRecording()
        stopBackspaceRepeat()
        dismissAltPopup()
        editorGeneration++
        hasComposingText = false
        pendingClipboardValue = null
        if (shiftState == ShiftState.ON) {
            shiftState = ShiftState.OFF
            updateShiftVisualsInPlace()
        }
        updateSuggestions()
    }

    private fun syncModelsInBackground() {
        asrExecutor.execute {
            if (modelManager.syncFromExternalDropDir() > 0) {
                mainHandler.post { refreshUiState() }
            }
        }
    }

    private fun resolveKeyboardHeightPx(): Int {
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        return if (isLandscape) {
            val screenH = resources.displayMetrics.heightPixels
            val capped = (screenH * 0.46f).roundToInt().coerceIn(dp(156), dp(200))
            capped
        } else {
            dp(kbPrefs.heightDp)
        }
    }

    private fun applyKeyboardHeight() {
        kbContainer?.layoutParams = kbContainer?.layoutParams?.apply {
            height = resolveKeyboardHeightPx() + lastBottomInsetPx
        }
    }

    // =========================================================================
    // Top Bar: Mic ALWAYS fixed on left | Tools OR Suggestions OR Recording OR Clipboard Preview
    // =========================================================================

    private fun buildTopBar(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR // NEVER mirror on language switch
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(46)
            )
            setPadding(dp(8), dp(4), dp(8), dp(4))
            isSoundEffectsEnabled = false
        }

        // Fixed Mic button with tiny mode badge (FA / EN+FA)
        val micWrap = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(38)).apply {
                marginEnd = dp(6)
            }
            clipChildren = false
            clipToPadding = false
        }
        val micBtn = ImageButton(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(38), dp(38)).apply {
                gravity = Gravity.CENTER
            }
            setImageResource(R.drawable.ic_mic)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            contentDescription = getString(R.string.cd_mic)
            isSoundEffectsEnabled = false
            setOnClickListener { toggleRecording() }
            setOnLongClickListener {
                switchMode(if (currentMode == VoiceMode.FA) VoiceMode.EN_FA else VoiceMode.FA)
                true
            }
        }
        btnMic = micBtn
        micWrap.addView(micBtn)
        row.addView(micWrap)

        // Readable single-tap voice mode pill (FA / EN+)
        val badge = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(3), dp(6), dp(3))
            includeFontPadding = false
            contentDescription = "تغییر حالت صوتی FA یا EN+FA"
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(26)
            ).apply { marginEnd = dp(4) }
            setOnClickListener {
                switchMode(if (currentMode == VoiceMode.FA) VoiceMode.EN_FA else VoiceMode.FA)
            }
        }
        micModeBadge = badge
        row.addView(badge)

        // Fixed "⋯" toggle so tools (emoji/clipboard/settings) are always 1 tap away
        val moreBtn = TextView(this).apply {
            text = "⋯"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            contentDescription = "ابزارها"
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(36)).apply { marginEnd = dp(2) }
            setOnClickListener {
                if (isRecording) return@setOnClickListener
                forceToolsVisible = !forceToolsVisible
                refreshTopBarMode()
            }
        }
        btnToolsToggle = moreBtn
        row.addView(moreBtn)

        val centerFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        }

        // Mode A: Idle tools [📋] [😀] [⚙]
        val tools = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        fun spacer() = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }
        tools.addView(spacer())
        tools.addView(createToolbarIconButton(R.drawable.ic_clipboard, getString(R.string.cd_clipboard)) {
            if (isRecording) return@createToolbarIconButton
            captureCurrentClip()
            kbPanel = if (kbPanel == KbPanel.CLIPBOARD) {
                if (isNumericField) KbPanel.NUMERIC else KbPanel.LETTERS
            } else KbPanel.CLIPBOARD
            rebuildKeyboardPanel()
            applyThemeToChrome()
            refreshTopBarMode()
        })
        tools.addView(spacer())
        val emojiBtn = createToolbarIconButton(R.drawable.ic_emoji, getString(R.string.cd_emoji)) {
            if (isRecording) return@createToolbarIconButton
            kbPanel = if (kbPanel == KbPanel.EMOJI) {
                if (isNumericField) KbPanel.NUMERIC else KbPanel.LETTERS
            } else KbPanel.EMOJI
            rebuildKeyboardPanel()
            applyThemeToChrome()
        }
        btnEmojiToggle = emojiBtn
        tools.addView(emojiBtn)
        tools.addView(spacer())
        tools.addView(createToolbarIconButton(R.drawable.ic_settings, getString(R.string.cd_settings)) {
            openSettings()
        })
        tools.addView(spacer())
        toolbarActionsRow = tools
        centerFrame.addView(tools)

        // Mode B: Suggestion Strip [ پیشنهاد ۲ | پیشنهاد ۱ | پیشنهاد ۳ ]
        val sugRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        suggestionButtons.clear()
        for (i in 0 until 3) {
            if (i > 0) {
                val sep = View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(1), dp(18))
                    tag = "sug_divider"
                }
                sugRow.addView(sep)
            }
            val tv = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(6), 0, dp(6), 0)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (i == 1) 15f else 14f)
                setTypeface(null, if (i == 1) Typeface.BOLD else Typeface.NORMAL)
                isSoundEffectsEnabled = false
                setOnClickListener {
                    if (isRecording) return@setOnClickListener
                    val word = text?.toString().orEmpty()
                    if (word.isNotEmpty()) applySuggestion(word)
                }
                setOnLongClickListener {
                    val word = text?.toString().orEmpty()
                    val isLearned = suggestionLearnedFlags.getOrNull(i) == true
                    if (word.isNotEmpty() && isLearned) {
                        suggestionEngine.forgetUserWordAsync(word, typingLang) {
                            Toast.makeText(this@TinyAsrImeService, getString(R.string.toast_word_forgotten, word), Toast.LENGTH_SHORT).show()
                            updateSuggestions()
                        }
                        true
                    } else false
                }
            }
            suggestionButtons.add(tv)
            sugRow.addView(tv)
        }
        suggestionRow = sugRow
        centerFrame.addView(sugRow)

        // Mode C: Recording strip [ status text + waveform ]
        val recRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(6), 0, dp(4), 0)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val recTv = TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
        }
        val wf = WaveformView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(22)).apply {
                marginStart = dp(6)
            }
        }
        val stopPill = TextView(this).apply {
            text = getString(R.string.stop_recording)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#D93025"))
                cornerRadius = dp(999).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(30)
            ).apply { marginStart = dp(6) }
            setOnClickListener { stopRecording() }
        }
        recordingStatusText = recTv
        waveformView = wf
        recRow.addView(recTv)
        recRow.addView(wf)
        recRow.addView(stopPill)
        recordingStrip = recRow
        centerFrame.addView(recRow)

        // Mode D: Clipboard preview strip
        val clipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(6), 0, dp(2), 0)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val clipTv = TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(8), 0, dp(8), 0)
            isSoundEffectsEnabled = false
            setOnClickListener {
                if (isRecording) return@setOnClickListener
                pendingClipboardValue?.let { commitTypedText(it) }
                pendingClipboardValue = null
                refreshTopBarMode()
            }
        }
        val clipClose = createToolbarIconButton(R.drawable.ic_close, getString(R.string.btn_close)) {
            pendingClipboardValue = null
            refreshTopBarMode()
        }
        clipboardPreviewText = clipTv
        clipRow.addView(clipTv)
        clipRow.addView(clipClose)
        clipboardPreviewRow = clipRow
        centerFrame.addView(clipRow)

        row.addView(centerFrame)
        return row
    }

    private fun createToolbarIconButton(iconRes: Int, cd: String, onClick: (View) -> Unit): ImageButton {
        return ImageButton(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(38))
            setImageResource(iconRes)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(9), dp(8), dp(9), dp(8))
            contentDescription = cd
            background = makeKeyDrawable(Color.TRANSPARENT, dp(999).toFloat(), isTransparentBase = true)
            imageTintList = ColorStateList.valueOf(colors.specialInk)
            isSoundEffectsEnabled = false
            setOnClickListener(onClick)
        }
    }

    private fun showClipboardPreview() {
        if (isRecording) return
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            val clip: ClipData? = cm.primaryClip
            if (clip != null && clip.itemCount > 0) {
                val text = clip.getItemAt(0).coerceToText(this)?.toString()?.trim()
                if (!text.isNullOrEmpty()) {
                    pendingClipboardValue = text
                    val snippet = text.replace('\n', ' ').take(40)
                    clipboardPreviewText?.text = getString(R.string.label_paste_preview, snippet)
                    refreshTopBarMode()
                }
            }
        } catch (_: Exception) {
        }
    }


    private fun captureCurrentClip() {
        try {
            val cm = clipboardManager ?: (getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager) ?: return
            val clip: ClipData = cm.primaryClip ?: return
            if (clip.itemCount <= 0) return
            // Respect Android 13+ sensitive clip flag (passwords/OTPs)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val extras = clip.description?.extras
                if (extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false) == true) return
            }
            val text = clip.getItemAt(0)?.coerceToText(this)?.toString() ?: return
            if (text.isNotBlank()) {
                kbPrefs.addClipboardItem(text)
            }
        } catch (_: Exception) {
        }
    }

    private fun buildStatusBanner(): LinearLayout {
        val banner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(28)
            ).apply {
                topMargin = dp(2)
                marginStart = dp(6)
                marginEnd = dp(6)
            }
            setPadding(dp(10), 0, dp(10), 0)
            setOnClickListener {
                if (!isRecording && (!hasAudioPermission() || !modelManager.getStatus().vadReady ||
                        modelManager.resolveAsrModel(currentMode) == null)
                ) {
                    openSettings()
                }
            }
        }
        val tv = TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        statusBannerText = tv
        banner.addView(tv)
        return banner
    }

    private fun refreshTopBarMode() {
        val showRec = isRecording
        val showClip = !showRec && pendingClipboardValue != null
        val showSug = !showRec && !showClip && !forceToolsVisible &&
            !isPasswordField && !isNumericField && !isEmailOrUriField &&
            kbPanel == KbPanel.LETTERS &&
            (currentSuggestionsPrefix.isNotEmpty() || currentBigramPrevWord.isNotEmpty()) &&
            suggestionButtons.any { it.text?.isNotEmpty() == true }
        btnToolsToggle?.visibility = if (!showRec && !showClip && !isPasswordField && !isNumericField && !isEmailOrUriField && kbPanel == KbPanel.LETTERS) View.VISIBLE else View.GONE

        recordingStrip?.visibility = if (showRec) View.VISIBLE else View.GONE
        clipboardPreviewRow?.visibility = if (showClip) View.VISIBLE else View.GONE
        suggestionRow?.visibility = if (showSug) View.VISIBLE else View.GONE
        toolbarActionsRow?.visibility = if (!showRec && !showClip && !showSug) View.VISIBLE else View.GONE
    }

    private fun applyThemeToChrome() {
        val c = colors
        kbContainer?.setBackgroundColor(c.bg)
        topBarView?.setBackgroundColor(c.bar)

        // Update toolbar buttons
        toolbarActionsRow?.let { row ->
            for (i in 0 until row.childCount) {
                val child = row.getChildAt(i)
                if (child is ImageButton) {
                    child.background = makeKeyDrawable(Color.TRANSPARENT, dp(999).toFloat(), isTransparentBase = true)
                    child.imageTintList = ColorStateList.valueOf(c.specialInk)
                }
            }
        }
        btnEmojiToggle?.setImageResource(if (kbPanel == KbPanel.EMOJI) R.drawable.ic_keyboard else R.drawable.ic_emoji)

        // Suggestion strip colors
        suggestionRow?.let { row ->
            for (i in 0 until row.childCount) {
                val child = row.getChildAt(i)
                if (child.tag == "sug_divider") {
                    child.setBackgroundColor(c.divider)
                } else if (child is TextView) {
                    child.setTextColor(c.keyInk)
                    child.background = makeKeyDrawable(Color.TRANSPARENT, dp(8).toFloat(), isTransparentBase = true)
                }
            }
        }

        // Clipboard preview colors
        clipboardPreviewText?.setTextColor(c.accent)
        clipboardPreviewText?.background = makeKeyDrawable(Color.TRANSPARENT, dp(8).toFloat(), isTransparentBase = true)
        clipboardPreviewRow?.let { row ->
            for (i in 0 until row.childCount) {
                val child = row.getChildAt(i)
                if (child is ImageButton) {
                    child.imageTintList = ColorStateList.valueOf(c.specialInk)
                }
            }
        }

        btnToolsToggle?.setTextColor(c.specialInk)
        btnToolsToggle?.background = makeKeyDrawable(Color.TRANSPARENT, dp(999).toFloat(), isTransparentBase = true)
        recordingStatusText?.setTextColor(c.danger)
        waveformView?.setColors(c.danger, c.hintInk)
        updateMicVisual()
    }

    private fun updateMicVisual() {
        val mic = btnMic ?: return
        val badge = micModeBadge ?: return
        val c = colors

        val effectiveMode = if (currentMode == VoiceMode.EN_FA && !modelManager.isReady(ModelKind.EN_FA) && modelManager.isReady(ModelKind.FA)) {
            VoiceMode.FA
        } else currentMode

        badge.text = if (effectiveMode == VoiceMode.FA) "FA" else "EN+"
        badge.background = GradientDrawable().apply {
            setColor(if (isRecording) c.danger else c.accent)
            cornerRadius = dp(6).toFloat()
        }
        badge.setTextColor(if (isRecording) Color.WHITE else c.accentInk)

        if (isRecording) {
            mic.background = makeKeyDrawable(c.danger, dp(999).toFloat())
            mic.imageTintList = ColorStateList.valueOf(Color.WHITE)
            startMicPulse()
        } else {
            stopMicPulse()
            mic.background = makeKeyDrawable(c.special, dp(999).toFloat())
            mic.imageTintList = ColorStateList.valueOf(c.specialInk)
        }
    }

    private fun startMicPulse() {
        val mic = btnMic ?: return
        if (micPulseAnimator?.isRunning == true) return
        micPulseAnimator = ObjectAnimator.ofFloat(mic, View.ALPHA, 1f, 0.65f).apply {
            duration = 550
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            start()
        }
    }

    private fun stopMicPulse() {
        micPulseAnimator?.cancel()
        micPulseAnimator = null
        btnMic?.alpha = 1f
    }

    // =========================================================================
    // Keyboard Panel Rendering
    // =========================================================================

    private fun rebuildKeyboardPanel() {
        val container = panelContainer ?: return
        container.removeAllViews()
        letterKeyBindings.clear()
        shiftKeyIcon = null

        val panelView = when (kbPanel) {
            KbPanel.LETTERS -> buildLettersPanel()
            KbPanel.SYMBOLS -> buildSymbolsPanel()
            KbPanel.EMOJI -> buildEmojiPanel()
            KbPanel.NUMERIC -> buildNumericPanel()
            KbPanel.CLIPBOARD -> buildClipboardPanel()
        }
        panelView.alpha = if (isRecording) 0.55f else 1f
        container.addView(panelView)
    }

    private fun updateRecordingDimState() {
        panelContainer?.getChildAt(0)?.alpha = if (isRecording) 0.55f else 1f
    }

    private fun buildLettersPanel(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            clipChildren = false
            clipToPadding = false
        }

        val isFa = typingLang == "fa"
        val numbers = if (isFa) KeyboardData.faNumbers else KeyboardData.enNumbers
        val rows = if (isFa) KeyboardData.faLetters else KeyboardData.enLetters
        val keySizeSp = computeKeyFontSp()

        // Numbers row
        val numRow = createKeyRow(0.76f)
        for (digit in numbers) {
            numRow.addView(createSimpleTextKey(digit, 1f, keySizeSp - 3f))
        }
        col.addView(numRow)

        // Letter rows
        rows.forEachIndexed { rowIdx, keys ->
            val r = createKeyRow(1f)
            if (rowIdx == 1 && !isFa) {
                val sidePad = (resources.displayMetrics.widthPixels * 0.045f).roundToInt()
                r.setPadding(sidePad, 0, sidePad, 0)
            }
            if (rowIdx == 2 && !isFa) {
                r.addView(createShiftKey(1.4f))
            }
            for (spec in keys) {
                r.addView(createLetterKey(spec, isFa, keySizeSp))
            }
            if (rowIdx == 2) {
                r.addView(createBackspaceKey(if (isFa) 1.2f else 1.4f))
            }
            col.addView(r)
        }

        col.addView(buildBottomRow(keySizeSp))
        return col
    }

    private fun buildSymbolsPanel(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            clipChildren = false
            clipToPadding = false
        }

        val isFa = typingLang == "fa"
        val rows = when {
            isFa && symbolsPage2 -> KeyboardData.faSymbolsMore
            isFa -> KeyboardData.faSymbols
            symbolsPage2 -> KeyboardData.enSymbolsMore
            else -> KeyboardData.enSymbols
        }
        val keySizeSp = computeKeyFontSp()

        rows.forEachIndexed { rowIdx, symbols ->
            val r = createKeyRow(if (rowIdx == 0) 0.80f else 1f)
            if (rowIdx == 2) {
                val toggleLabel = if (symbolsPage2) (if (isFa) "؟۳۲۱" else "?123") else "=\\<"
                r.addView(
                    createSpecialTextKey(
                        label = toggleLabel,
                        weight = 1.35f,
                        textSizeSp = keySizeSp - 5f
                    ) {
                        symbolsPage2 = !symbolsPage2
                        rebuildKeyboardPanel()
                    }
                )
            }
            for (sym in symbols) {
                if (sym == KeyboardData.ZWNJ) {
                    r.addView(createZwnjSymbolKey(1f, keySizeSp - 5f))
                } else {
                    r.addView(createSimpleTextKey(sym, 1f, keySizeSp - 1f))
                }
            }
            if (rowIdx == 2) {
                r.addView(createBackspaceKey(1.35f))
            }
            col.addView(r)
        }

        col.addView(buildSymbolsBottomRow(keySizeSp))
        return col
    }

    private fun buildSymbolsBottomRow(keySizeSp: Float): LinearLayout {
        val isFa = typingLang == "fa"
        val row = createKeyRow(0.95f)

        // [اب‌پ] / [ABC] return to letters
        row.addView(
            createSpecialTextKey(
                label = if (isFa) "اب‌پ" else "ABC",
                weight = 1.38f,
                textSizeSp = keySizeSp - 4f
            ) {
                kbPanel = KbPanel.LETTERS
                symbolsPage2 = false
                rebuildKeyboardPanel()
                refreshTopBarMode()
            }
        )

        // Comma
        row.addView(createSimpleTextKey(",", 0.86f, keySizeSp))

        // Stacked [12 / 34] numeric pad switch
        row.addView(
            createSpecialTextKey(
                label = "12\n34",
                weight = 0.86f,
                textSizeSp = 11f
            ) {
                kbPanel = KbPanel.NUMERIC
                symbolsPage2 = false
                rebuildKeyboardPanel()
                refreshTopBarMode()
            }
        )

        // Space bar
        val spaceLabel = if (isFa) getString(R.string.label_space_fa) else getString(R.string.label_space_en)
        row.addView(createSpaceKey(2.85f, spaceLabel))

        // Period
        row.addView(createSimpleTextKey(".", 0.86f, keySizeSp))

        // Enter
        row.addView(createEnterKey(1.30f))
        return row
    }

    private fun buildNumericPanel(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val numRows = listOf(
            listOf("1", "2", "3", "-"),
            listOf("4", "5", "6", "+"),
            listOf("7", "8", "9", ".")
        )
        numRows.forEach { items ->
            val r = createKeyRow(1f)
            items.forEachIndexed { idx, ch ->
                if (idx == 3) {
                    r.addView(createSpecialTextKey(ch, 0.9f, 20f) {
                        if (!isRecording) commitTypedText(ch)
                    })
                } else {
                    r.addView(createSimpleTextKey(ch, 1.1f, 22f))
                }
            }
            col.addView(r)
        }
        val lastRow = createKeyRow(1f)
        lastRow.addView(createSimpleTextKey("*", 1.1f, 20f))
        lastRow.addView(createSimpleTextKey("0", 1.1f, 22f))
        lastRow.addView(createSimpleTextKey("#", 1.1f, 20f))
        lastRow.addView(createBackspaceKey(0.9f))
        col.addView(lastRow)

        val enterRow = createKeyRow(0.9f)
        enterRow.addView(createSpecialTextKey("ABC", 1.2f, 15f) {
            kbPanel = KbPanel.LETTERS
            rebuildKeyboardPanel()
            refreshTopBarMode()
        })
        enterRow.addView(createSpaceKey(2.0f, getString(R.string.key_space)))
        enterRow.addView(createEnterKey(1.3f))
        col.addView(enterRow)
        return col
    }

    private fun buildBottomRow(keySizeSp: Float): LinearLayout {
        val isFa = typingLang == "fa"
        val row = createKeyRow(0.94f)

        // [؟۳۲۱] / [?123]
        val symLabel = if (kbPanel == KbPanel.SYMBOLS) {
            if (isFa) "اب‌پ" else "ABC"
        } else {
            if (isFa) "؟۳۲۱" else "?123"
        }
        row.addView(
            createSpecialTextKey(symLabel, 1.38f, keySizeSp - 4f) {
                kbPanel = if (kbPanel == KbPanel.SYMBOLS) KbPanel.LETTERS else KbPanel.SYMBOLS
                symbolsPage2 = false
                rebuildKeyboardPanel()
                refreshTopBarMode()
            }
        )

        // Comma key with subtle emoji hint (tap = ،, long-press = Emoji panel)
        val commaChar = when {
            isEmailOrUriField -> "@"
            isFa -> "،"
            else -> ","
        }
        row.addView(createCommaEmojiKey(commaChar, 0.90f, keySizeSp))

        // [🌐] Language switch
        row.addView(createGlobeKey(0.86f))

        // Space bar with 24dp cursor-slide threshold
        val spaceLabel = if (isFa) getString(R.string.label_space_fa) else getString(R.string.label_space_en)
        row.addView(createSpaceKey(if (isFa) 2.50f else 3.25f, spaceLabel))

        // Direct one-tap ZWNJ icon key right of Space bar for Persian
        if (isFa) {
            row.addView(createZwnjSymbolKey(0.82f, 10f))
        }

        // Period key with subtle hint (long-press ؟ / ?)
        row.addView(createPeriodKey(0.90f, keySizeSp, isFa))

        // [↵] Dynamic Enter/Send/Search/Done/Next
        row.addView(createEnterKey(1.30f))
        return row
    }

    private fun buildEmojiPanel(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val c = colors
        val isFa = typingLang == "fa"
        val recents = kbPrefs.getRecentEmojis()
        val categories = buildList {
            if (recents.isNotEmpty()) {
                add(EmojiCategory("اخیر", "🕒", recents))
            }
            addAll(KeyboardData.emojiCategories)
        }
        val safeIdx = emojiCategoryIndex.coerceIn(0, categories.lastIndex)

        val catRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(36)
            ).apply { bottomMargin = dp(4) }
        }
        categories.forEachIndexed { idx, cat ->
            val selected = idx == safeIdx
            val tab = TextView(this).apply {
                text = cat.icon
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                gravity = Gravity.CENTER
                contentDescription = cat.nameFa
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    marginStart = dp(2)
                    marginEnd = dp(2)
                }
                background = makeKeyDrawable(
                    if (selected) c.special else Color.TRANSPARENT,
                    dp(999).toFloat(),
                    isTransparentBase = !selected
                )
                setOnClickListener {
                    emojiCategoryIndex = idx
                    rebuildKeyboardPanel()
                }
            }
            catRow.addView(tab)
        }
        col.addView(catRow)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply { bottomMargin = dp(4) }
            background = GradientDrawable().apply {
                setColor(c.key)
                cornerRadius = dp(12).toFloat()
            }
            setPadding(dp(4), dp(4), dp(4), dp(4))
            isVerticalScrollBarEnabled = false
        }
        val gridCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val cols = 8
        categories[safeIdx].items.chunked(cols).forEach { chunk ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(38)
                )
            }
            for (emoji in chunk) {
                val cell = TextView(this).apply {
                    text = emoji
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                    background = makeKeyDrawable(Color.TRANSPARENT, dp(8).toFloat(), isTransparentBase = true)
                    setOnClickListener {
                        if (isRecording) return@setOnClickListener
                        kbPrefs.addRecentEmoji(emoji)
                        commitTypedText(emoji)
                    }
                }
                row.addView(cell)
            }
            repeat(cols - chunk.size) {
                row.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                })
            }
            gridCol.addView(row)
        }
        scroll.addView(gridCol)
        col.addView(scroll)

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(42)
            )
            setPadding(dp(2), 0, dp(2), 0)
        }
        val backBtn = createSpecialTextKey(getString(R.string.label_back_to_keyboard), 2.0f, 12f) {
            kbPanel = if (isNumericField) KbPanel.NUMERIC else KbPanel.LETTERS
            rebuildKeyboardPanel()
            applyThemeToChrome()
            refreshTopBarMode()
        }
        bottom.addView(backBtn)
        bottom.addView(createSpaceKey(3.0f, if (isFa) getString(R.string.label_space_fa) else getString(R.string.label_space_en)))
        bottom.addView(createBackspaceKey(1.4f))
        col.addView(bottom)
        return col
    }

    private fun buildClipboardPanel(): View {
        val c = colors
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setPadding(dp(6), dp(4), dp(6), dp(2))
        }

        val items = kbPrefs.getClipboardHistory()
        if (items.isEmpty()) {
            col.addView(TextView(this).apply {
                text = getString(R.string.clipboard_empty)
                setTextColor(c.hintInk)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            })
        } else {
            val scroll = ScrollView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                ).apply { bottomMargin = dp(6) }
                isVerticalScrollBarEnabled = false
            }
            val listCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

            items.forEachIndexed { idx, rawText ->
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(5) }
                    background = makeKeyDrawable(c.key, dp(10).toFloat())
                    setPadding(dp(12), dp(8), dp(6), dp(8))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        if (isRecording) return@setOnClickListener
                        commitTypedText(rawText)
                        kbPanel = if (isNumericField) KbPanel.NUMERIC else KbPanel.LETTERS
                        rebuildKeyboardPanel()
                        applyThemeToChrome()
                        refreshTopBarMode()
                    }
                }

                val preview = TextView(this).apply {
                    text = rawText.replace('\n', ' ').trim()
                    setTextColor(c.keyInk)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER_VERTICAL or Gravity.START
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }

                val deleteBtn = ImageButton(this).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply {
                        marginStart = dp(4)
                    }
                    setImageResource(R.drawable.ic_close)
                    imageTintList = ColorStateList.valueOf(c.hintInk)
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    background = makeKeyDrawable(Color.TRANSPARENT, dp(999).toFloat(), isTransparentBase = true)
                    contentDescription = getString(R.string.btn_delete)
                    setOnClickListener {
                        kbPrefs.removeClipboardItem(idx)
                        rebuildKeyboardPanel()
                    }
                }

                card.addView(preview)
                card.addView(deleteBtn)
                listCol.addView(card)
            }
            scroll.addView(listCol)
            col.addView(scroll)
        }

        // Bottom row: Back to keyboard | Clear all (if non-empty)
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(42)
            )
        }
        bottom.addView(createSpecialTextKey(getString(R.string.label_back_to_keyboard), 1.5f, 12.5f) {
            kbPanel = if (isNumericField) KbPanel.NUMERIC else KbPanel.LETTERS
            rebuildKeyboardPanel()
            applyThemeToChrome()
            refreshTopBarMode()
        })
        if (items.isNotEmpty()) {
            bottom.addView(createSpecialTextKey(getString(R.string.clipboard_clear_all), 1f, 12f) {
                kbPrefs.clearClipboardHistory()
                rebuildKeyboardPanel()
            })
        }
        col.addView(bottom)
        return col
    }

    // =========================================================================
    // Key Factories (Theme-aware, ACTION_DOWN ordering, TalkBack-friendly)
    // =========================================================================

    private fun createKeyRow(weight: Float): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                weight
            ).apply {
                topMargin = dp(4)
            }
            setPadding(dp(2), 0, dp(2), 0)
            clipChildren = false
            clipToPadding = false
        }
    }

    private fun keyMarginParams(weight: Float): LinearLayout.LayoutParams {
        // Touch target fills 100% of the slot; visual gap is drawn via InsetDrawable inside makeKeyDrawable.
        return LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
    }

    private fun createLetterKey(spec: KeySpec, isFa: Boolean, textSizeSp: Float): View {
        val c = colors
        val displayMain = formatLetterLabel(spec, isFa)

        val cell = FrameLayout(this).apply {
            layoutParams = keyMarginParams(1f)
            background = makeKeyDrawable(c.key, dp(8).toFloat())
            isSoundEffectsEnabled = false
            isClickable = true
            isFocusable = true
            contentDescription = if (spec.alt != null) "$displayMain (${spec.alt})" else displayMain
        }

        // Subtle alt character hint in top-end corner
        if (spec.alt != null) {
            cell.addView(TextView(this).apply {
                text = spec.alt
                setTextColor(c.hintInk)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                includeFontPadding = false
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.END
                    topMargin = dp(2)
                    marginEnd = dp(3)
                }
            })
        }

        val mainTv = TextView(this).apply {
            text = displayMain
            setTextColor(c.keyInk)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
            gravity = Gravity.CENTER
            includeFontPadding = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        cell.addView(mainTv)
        letterKeyBindings.add(LetterKeyBinding(spec, mainTv, isFa))

        // TalkBack / accessibility click handler
        cell.setOnClickListener {
            if (isRecording) return@setOnClickListener
            commitTypedText(formatLetterLabel(spec, isFa))
            if (shiftState == ShiftState.ON) {
                shiftState = ShiftState.OFF
                updateShiftVisualsInPlace()
            }
        }

        var longPressed = false
        var committedOnDown = false
        val longPressRunnable = Runnable {
            val alt = spec.alt ?: return@Runnable
            if (isRecording) return@Runnable
            longPressed = true
            pendingDownCommit = null
            showAltPopup(cell, alt)
            commitTypedText(alt)
            if (shiftState == ShiftState.ON) {
                shiftState = ShiftState.OFF
                updateShiftVisualsInPlace()
            }
        }

        cell.setOnTouchListener { v, event ->
            if (isTalkBackEnabled()) return@setOnTouchListener false
            if (isRecording) return@setOnTouchListener true
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // Flush any prior pending key so two-thumb rapid typing never swaps order
                    flushPendingDownCommit()
                    v.isPressed = true
                    longPressed = false
                    committedOnDown = false

                    val charToCommit = formatLetterLabel(spec, isFa)
                    performKeyHaptic(v)
                    showKeyPreview(v, charToCommit)
                    if (spec.alt == null) {
                        commitTypedText(charToCommit)
                        committedOnDown = true
                        if (shiftState == ShiftState.ON) {
                            shiftState = ShiftState.OFF
                            updateShiftVisualsInPlace()
                        }
                    } else {
                        val commitFn: () -> Unit = {
                            if (!committedOnDown && !longPressed) {
                                commitTypedText(charToCommit)
                                committedOnDown = true
                                if (shiftState == ShiftState.ON) {
                                    shiftState = ShiftState.OFF
                                    updateShiftVisualsInPlace()
                                }
                            }
                        }
                        pendingDownCommit = commitFn
                        activeLongPressRunnable = longPressRunnable
                        mainHandler.postDelayed(longPressRunnable, 360L)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    v.isPressed = false
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (!longPressed && !committedOnDown) {
                        val fn = pendingDownCommit
                        pendingDownCommit = null
                        fn?.invoke()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    mainHandler.removeCallbacks(longPressRunnable)
                    pendingDownCommit = null
                    true
                }
                else -> false
            }
        }

        return cell
    }

    private fun flushPendingDownCommit() {
        activeLongPressRunnable?.let { mainHandler.removeCallbacks(it) }
        activeLongPressRunnable = null
        val fn = pendingDownCommit
        pendingDownCommit = null
        fn?.invoke()
    }

    private fun formatLetterLabel(spec: KeySpec, isFa: Boolean): String = when {
        isFa -> spec.main
        shiftState != ShiftState.OFF -> spec.main.uppercase()
        else -> spec.main
    }

    private fun updateShiftVisualsInPlace() {
        for (binding in letterKeyBindings) {
            binding.label.text = formatLetterLabel(binding.spec, binding.isFa)
        }
        shiftKeyIcon?.let { btn ->
            val active = shiftState != ShiftState.OFF
            btn.background = makeKeyDrawable(if (active) colors.accent else colors.special, dp(8).toFloat())
            btn.imageTintList = ColorStateList.valueOf(if (active) colors.accentInk else colors.specialInk)
            btn.setImageResource(if (shiftState == ShiftState.CAPS) R.drawable.ic_shift_filled else R.drawable.ic_shift)
        }
    }

    private fun createSimpleTextKey(label: String, weight: Float, textSizeSp: Float): View {
        val c = colors
        return TextView(this).apply {
            text = label
            setTextColor(c.keyInk)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
            gravity = Gravity.CENTER
            includeFontPadding = false
            layoutParams = keyMarginParams(weight)
            background = makeKeyDrawable(c.key, dp(8).toFloat())
            isSoundEffectsEnabled = false
            setOnClickListener {
                if (isRecording) return@setOnClickListener
                flushPendingDownCommit()
                commitTypedText(label)
            }
        }
    }

    private fun createZwnjSymbolKey(weight: Float, textSizeSp: Float): View {
        val c = colors
        return ImageView(this).apply {
            setImageResource(R.drawable.ic_zwnj)
            imageTintList = ColorStateList.valueOf(c.keyInk)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            val pad = dp(8)
            setPadding(pad, pad, pad, pad)
            contentDescription = getString(R.string.cd_zwnj)
            layoutParams = keyMarginParams(weight)
            background = makeKeyDrawable(c.key, dp(8).toFloat())
            isSoundEffectsEnabled = false
            setOnClickListener {
                if (isRecording) return@setOnClickListener
                performKeyHaptic(this)
                flushPendingDownCommit()
                commitTypedText(KeyboardData.ZWNJ)
            }
        }
    }

    private fun createCommaEmojiKey(commaChar: String, weight: Float, textSizeSp: Float): View {
        val c = colors
        return FrameLayout(this).apply {
            layoutParams = keyMarginParams(weight)
            background = makeKeyDrawable(c.key, dp(8).toFloat())
            contentDescription = commaChar
            isSoundEffectsEnabled = false
            val hint = ImageView(this@TinyAsrImeService).apply {
                setImageResource(R.drawable.ic_emoji)
                imageTintList = ColorStateList.valueOf(c.hintInk)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                layoutParams = FrameLayout.LayoutParams(dp(12), dp(12), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                    topMargin = dp(4)
                }
            }
            val main = TextView(this@TinyAsrImeService).apply {
                text = commaChar
                setTextColor(c.keyInk)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
                gravity = Gravity.CENTER
                includeFontPadding = false
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                ).apply { topMargin = dp(6) }
            }
            addView(hint)
            addView(main)
            setOnClickListener {
                if (isRecording) return@setOnClickListener
                performKeyHaptic(this)
                flushPendingDownCommit()
                commitTypedText(commaChar)
            }
            setOnLongClickListener {
                if (isRecording) return@setOnLongClickListener true
                performKeyHaptic(this)
                kbPanel = KbPanel.EMOJI
                rebuildKeyboardPanel()
                refreshTopBarMode()
                true
            }
        }
    }

    private fun createPeriodKey(weight: Float, textSizeSp: Float, isFa: Boolean): View {
        val c = colors
        return FrameLayout(this).apply {
            layoutParams = keyMarginParams(weight)
            background = makeKeyDrawable(c.key, dp(8).toFloat())
            contentDescription = "."
            isSoundEffectsEnabled = false
            val hint = TextView(this@TinyAsrImeService).apply {
                text = if (isFa) "؟" else "?"
                setTextColor(c.hintInk)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                includeFontPadding = false
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.CENTER_HORIZONTAL
                ).apply { topMargin = dp(3) }
            }
            val main = TextView(this@TinyAsrImeService).apply {
                text = "."
                setTextColor(c.keyInk)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
                gravity = Gravity.CENTER
                includeFontPadding = false
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                ).apply { topMargin = dp(4) }
            }
            addView(hint)
            addView(main)
            setOnClickListener {
                if (isRecording) return@setOnClickListener
                performKeyHaptic(this)
                flushPendingDownCommit()
                commitTypedText(".")
            }
            setOnLongClickListener {
                if (isRecording) return@setOnLongClickListener true
                performKeyHaptic(this)
                val alt = if (isFa) "؟" else "?"
                showAltPopup(this, alt)
                commitTypedText(alt)
                true
            }
        }
    }

    private fun createSpecialTextKey(
        label: String,
        weight: Float,
        textSizeSp: Float,
        onClick: () -> Unit
    ): View {
        val c = colors
        return TextView(this).apply {
            text = label
            setTextColor(c.specialInk)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
            gravity = Gravity.CENTER
            includeFontPadding = false
            layoutParams = keyMarginParams(weight)
            background = makeKeyDrawable(c.special, dp(8).toFloat())
            isSoundEffectsEnabled = false
            setOnClickListener {
                flushPendingDownCommit()
                onClick()
            }
        }
    }

    private fun createSpaceKey(weight: Float, label: String): View {
        val c = colors
        val tv = TextView(this).apply {
            text = label
            setTextColor(c.hintInk)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            gravity = Gravity.CENTER
            contentDescription = getString(R.string.key_space)
            layoutParams = keyMarginParams(weight)
            background = makeKeyDrawable(c.key, dp(8).toFloat())
            isSoundEffectsEnabled = false
            isClickable = true
            isFocusable = true
        }

        // TalkBack click support
        tv.setOnClickListener {
            if (isRecording) return@setOnClickListener
            flushPendingDownCommit()
            commitSpaceAndLearn()
        }

        var downX = 0f
        var draggingCursor = false
        var longPressedZwnj = false
        val stepPx = dp(24).toFloat()

        val zwnjRunnable = Runnable {
            if (draggingCursor || isRecording || typingLang != "fa") return@Runnable
            longPressedZwnj = true
            showAltPopup(tv, "نیم‌فاصله")
            commitTypedText(KeyboardData.ZWNJ)
        }

        tv.setOnTouchListener { v, event ->
            if (isTalkBackEnabled()) return@setOnTouchListener false
            if (isRecording) return@setOnTouchListener true
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    flushPendingDownCommit()
                    v.isPressed = true
                    downX = event.x
                    draggingCursor = false
                    longPressedZwnj = false
                    if (typingLang == "fa") {
                        mainHandler.postDelayed(zwnjRunnable, 420L)
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.x - downX
                    if (abs(dx) >= stepPx) {
                        mainHandler.removeCallbacks(zwnjRunnable)
                        draggingCursor = true
                        val steps = (dx / stepPx).toInt()
                        val keyCode = if (steps < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
                        repeat(abs(steps)) {
                            currentInputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
                            currentInputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
                        }
                        downX += steps * stepPx
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    v.isPressed = false
                    mainHandler.removeCallbacks(zwnjRunnable)
                    if (!draggingCursor && !longPressedZwnj) {
                        commitSpaceAndLearn()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    mainHandler.removeCallbacks(zwnjRunnable)
                    true
                }
                else -> false
            }
        }
        return tv
    }

    private fun createShiftKey(weight: Float): View {
        val c = colors
        val active = shiftState != ShiftState.OFF
        return ImageButton(this).apply {
            shiftKeyIcon = this
            layoutParams = keyMarginParams(weight)
            background = makeKeyDrawable(if (active) c.accent else c.special, dp(8).toFloat())
            isSoundEffectsEnabled = false
            setImageResource(if (shiftState == ShiftState.CAPS) R.drawable.ic_shift_filled else R.drawable.ic_shift)
            imageTintList = ColorStateList.valueOf(if (active) c.accentInk else c.specialInk)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            contentDescription = getString(R.string.cd_shift)
            setOnClickListener {
                flushPendingDownCommit()
                val now = System.currentTimeMillis()
                shiftState = if (now - lastShiftTapMs < 350L) {
                    ShiftState.CAPS
                } else {
                    if (shiftState == ShiftState.OFF) ShiftState.ON else ShiftState.OFF
                }
                lastShiftTapMs = now
                updateShiftVisualsInPlace()
            }
        }
    }

    private fun createBackspaceKey(weight: Float): View {
        val c = colors
        val btn = ImageButton(this).apply {
            layoutParams = keyMarginParams(weight)
            background = makeKeyDrawable(c.special, dp(8).toFloat())
            isSoundEffectsEnabled = false
            isClickable = true
            isFocusable = true
            setImageResource(R.drawable.ic_backspace)
            imageTintList = ColorStateList.valueOf(c.specialInk)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            contentDescription = getString(R.string.cd_backspace)
        }
        // TalkBack activation
        btn.setOnClickListener {
            if (isRecording) return@setOnClickListener
            flushPendingDownCommit()
            handleBackspace()
        }
        btn.setOnTouchListener { v, event ->
            if (isTalkBackEnabled()) return@setOnTouchListener false
            if (isRecording) return@setOnTouchListener true
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    flushPendingDownCommit()
                    v.isPressed = true
                    handleBackspace()
                    startBackspaceRepeat()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    stopBackspaceRepeat()
                    true
                }
                else -> false
            }
        }
        return btn
    }

    private fun createGlobeKey(weight: Float): View {
        val c = colors
        return ImageButton(this).apply {
            layoutParams = keyMarginParams(weight)
            background = makeKeyDrawable(c.special, dp(8).toFloat())
            setImageResource(R.drawable.ic_globe)
            imageTintList = ColorStateList.valueOf(c.specialInk)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            contentDescription = getString(R.string.cd_globe)
            isSoundEffectsEnabled = false
            setOnClickListener {
                flushPendingDownCommit()
                toggleTypingLanguage()
            }
            setOnLongClickListener {
                switchToPreviousKeyboard()
                true
            }
        }
    }

    private fun createEnterKey(weight: Float): View {
        val c = colors
        val iconRes = when {
            isMultiLineField -> if (typingLang == "fa") R.drawable.ic_enter_rtl else R.drawable.ic_enter
            enterImeAction == EditorInfo.IME_ACTION_SEARCH -> R.drawable.ic_search
            enterImeAction == EditorInfo.IME_ACTION_SEND -> R.drawable.ic_send
            enterImeAction == EditorInfo.IME_ACTION_DONE -> R.drawable.ic_check
            enterImeAction == EditorInfo.IME_ACTION_NEXT -> R.drawable.ic_next
            else -> if (typingLang == "fa") R.drawable.ic_enter_rtl else R.drawable.ic_enter
        }
        return ImageButton(this).apply {
            layoutParams = keyMarginParams(weight)
            background = makeKeyDrawable(c.accent, dp(8).toFloat())
            isSoundEffectsEnabled = false
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(c.accentInk)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            contentDescription = getString(R.string.cd_enter)
            setOnClickListener {
                if (isRecording) return@setOnClickListener
                flushPendingDownCommit()
                handleEnter()
            }
        }
    }

    // =========================================================================
    // Typing & Suggestion Helpers
    // =========================================================================

    private fun toggleTypingLanguage() {
        typingLang = if (typingLang == "fa") "en" else "fa"
        kbPrefs.typingLang = typingLang
        shiftState = ShiftState.OFF
        if (kbPanel == KbPanel.EMOJI || kbPanel == KbPanel.CLIPBOARD) kbPanel = KbPanel.LETTERS
        applyThemeToChrome()
        rebuildKeyboardPanel()
        updateSuggestions()
        refreshTopBarMode()
        refreshUiState()
    }

    private fun isWordChar(ch: Char): Boolean {
        return ch.isLetterOrDigit() || ch == '\u200C' || ch == '\'' ||
            ch in '\u064B'..'\u065F' || ch == '\u0670'
    }

    private fun shouldAutoCapEnglish(): Boolean {
        if (typingLang != "en" || isPasswordField || isEmailOrUriField || isNumericField) return false
        val ic = currentInputConnection ?: return false
        val before = ic.getTextBeforeCursor(32, 0)?.toString() ?: return true
        val trimmed = before.trimEnd()
        if (trimmed.isEmpty()) return true
        val last = trimmed.last()
        return last == '.' || last == '!' || last == '?' || last == '\n'
    }

    private fun applyAutoCapIfNeeded() {
        if (typingLang != "en" || shiftState == ShiftState.CAPS) return
        val wantShift = shouldAutoCapEnglish()
        if (wantShift && shiftState == ShiftState.OFF) {
            shiftState = ShiftState.ON
            updateShiftVisualsInPlace()
        }
    }

    private fun commitTypedText(text: String) {
        if (isRecording) return
        val ic = currentInputConnection ?: return
        hasComposingText = false
        pendingClipboardValue = null
        forceToolsVisible = false
        lastAutoCorrection = null

        val isClosingPunct = text.length == 1 && text[0] in setOf('.', '،', ',', '؟', '?', '!', '؛', ';', ':')
        if (isClosingPunct && lastAutoSpaceFromSuggestion) {
            val prevChar = ic.getTextBeforeCursor(1, 0)?.toString()
            if (prevChar == " ") {
                ic.deleteSurroundingText(1, 0)
            }
        }
        lastAutoSpaceFromSuggestion = false
        ic.commitText(text, 1)
        updateSuggestions()
        if (text == " " || text == "." || text == "!" || text == "?") {
            applyAutoCapIfNeeded()
        }
    }

    private fun commitSpaceAndLearn() {
        if (isRecording) return
        val ic = currentInputConnection ?: return
        val word = getCurrentWordPrefix()
        val autoCorr = currentAutoCorrectCandidate
        val allowLearn = !isPasswordField && !isIncognitoField && !isEmailOrUriField

        if (word.isNotEmpty() && autoCorr != null && autoCorr != word && !isPasswordField && !isEmailOrUriField) {
            val suffix = getCurrentWordSuffix()
            ic.beginBatchEdit()
            ic.deleteSurroundingText(word.length, suffix.length)
            ic.commitText("$autoCorr ", 1)
            ic.endBatchEdit()
            lastAutoCorrection = word to autoCorr
            lastAutoSpaceFromSuggestion = true
            if (allowLearn) {
                suggestionEngine.learnWordAsync(autoCorr, typingLang, allowLearning = true)
            }
            currentAutoCorrectCandidate = null
            updateSuggestions()
            applyAutoCapIfNeeded()
            return
        }

        lastAutoCorrection = null
        if (word.isNotEmpty() && allowLearn) {
            suggestionEngine.learnWordAsync(word, typingLang, allowLearning = true)
            val prevBefore = getPreviousWord(skipTrailingWord = true)
            if (prevBefore.isNotEmpty()) {
                suggestionEngine.learnBigramAsync(prevBefore, word, typingLang, allowLearning = true)
            }
        }
        commitTypedText(" ")
    }

    private fun getCurrentWordPrefix(): String {
        val ic = currentInputConnection ?: return ""
        val before = ic.getTextBeforeCursor(40, 0)?.toString() ?: return ""
        var i = before.length - 1
        while (i >= 0 && isWordChar(before[i])) i--
        return before.substring(i + 1)
    }

    private fun getCurrentWordSuffix(): String {
        val ic = currentInputConnection ?: return ""
        val after = ic.getTextAfterCursor(40, 0)?.toString() ?: return ""
        var i = 0
        while (i < after.length && isWordChar(after[i])) i++
        return after.substring(0, i)
    }

    private fun getPreviousWord(skipTrailingWord: Boolean = false): String {
        val ic = currentInputConnection ?: return ""
        val before = ic.getTextBeforeCursor(80, 0)?.toString() ?: return ""
        var i = before.length - 1
        if (skipTrailingWord) {
            while (i >= 0 && isWordChar(before[i])) i--
        }
        while (i >= 0 && before[i].isWhitespace()) i--
        if (i < 0) return ""
        val end = i + 1
        while (i >= 0 && isWordChar(before[i])) i--
        return before.substring(i + 1, end)
    }

    private fun applySuggestionResult(result: SuggestionResult) {
        suggestionLearnedFlags.clear()
        suggestionButtons.forEachIndexed { idx, tv ->
            tv.text = result.items.getOrElse(idx) { "" }
            suggestionLearnedFlags.add(result.isUserLearned.getOrElse(idx) { false })
        }
        currentAutoCorrectCandidate = result.autoCorrect
        refreshTopBarMode()
    }

    private fun updateSuggestions() {
        if (isPasswordField || isNumericField || isEmailOrUriField || kbPanel != KbPanel.LETTERS) {
            currentSuggestionsPrefix = ""
            currentBigramPrevWord = ""
            currentAutoCorrectCandidate = null
            suggestionButtons.forEach { it.text = "" }
            suggestionLearnedFlags.clear()
            refreshTopBarMode()
            return
        }
        val prefix = getCurrentWordPrefix()
        currentSuggestionsPrefix = prefix
        if (prefix.isEmpty()) {
            val prevWord = getPreviousWord(skipTrailingWord = false)
            currentBigramPrevWord = prevWord
            currentAutoCorrectCandidate = null
            if (prevWord.isEmpty()) {
                suggestionButtons.forEach { it.text = "" }
                suggestionLearnedFlags.clear()
                refreshTopBarMode()
                return
            }
            suggestionEngine.predictNextAsync(prevWord, typingLang) { resultPrev, result ->
                if (currentSuggestionsPrefix.isNotEmpty() || resultPrev != currentBigramPrevWord) return@predictNextAsync
                applySuggestionResult(result)
            }
            return
        }
        currentBigramPrevWord = ""
        val prevContext = getPreviousWord(skipTrailingWord = true)
        suggestionEngine.suggestAsync(prefix, prevContext, typingLang) { resultPrefix, result ->
            if (resultPrefix != currentSuggestionsPrefix) return@suggestAsync
            applySuggestionResult(result)
        }
    }

    private fun applySuggestion(word: String) {
        if (word.isEmpty() || isRecording) return
        val ic = currentInputConnection ?: return
        val prefix = getCurrentWordPrefix()
        val suffix = getCurrentWordSuffix()
        ic.beginBatchEdit()
        if (prefix.isNotEmpty() || suffix.isNotEmpty()) {
            ic.deleteSurroundingText(prefix.length, suffix.length)
        }
        ic.commitText("$word ", 1)
        ic.endBatchEdit()
        hasComposingText = false
        lastAutoSpaceFromSuggestion = true
        lastAutoCorrection = null
        if (!isPasswordField && !isIncognitoField) {
            suggestionEngine.learnWordAsync(word, typingLang, allowLearning = true)
            val prevForBi = if (prefix.isEmpty()) currentBigramPrevWord else getPreviousWord(skipTrailingWord = true)
            if (prevForBi.isNotEmpty()) {
                suggestionEngine.learnBigramAsync(prevForBi, word, typingLang, allowLearning = true)
            }
        }
        updateSuggestions()
        applyAutoCapIfNeeded()
    }

    /** Grapheme-cluster-safe backspace with explicit ZWNJ-only deletion and auto-correct undo. */
    private fun handleBackspace() {
        val ic = currentInputConnection ?: return
        // Backspace right after an auto-correction restores the original typed word
        val pendingUndo = lastAutoCorrection
        if (pendingUndo != null) {
            val (original, replacement) = pendingUndo
            val tail = ic.getTextBeforeCursor(replacement.length + 1, 0)?.toString()
            if (tail == "$replacement ") {
                ic.beginBatchEdit()
                ic.deleteSurroundingText(tail.length, 0)
                ic.commitText(original, 1)
                ic.endBatchEdit()
                lastAutoCorrection = null
                lastAutoSpaceFromSuggestion = false
                updateSuggestions()
                return
            }
            lastAutoCorrection = null
        }

        lastAutoSpaceFromSuggestion = false
        val selected = ic.getSelectedText(0)
        if (!selected.isNullOrEmpty()) {
            ic.commitText("", 1)
        } else {
            val before = ic.getTextBeforeCursor(24, 0)?.toString()
            if (!before.isNullOrEmpty()) {
                if (before.last() == '\u200C') {
                    // Delete ONLY ZWNJ, never the preceding Persian letter
                    ic.deleteSurroundingText(1, 0)
                } else {
                    val bi = BreakIterator.getCharacterInstance()
                    bi.setText(before)
                    val end = bi.last()
                    val start = bi.previous()
                    val deleteLen = if (start != BreakIterator.DONE && end > start) end - start else 1
                    ic.deleteSurroundingText(deleteLen, 0)
                }
            } else {
                ic.deleteSurroundingText(1, 0)
            }
        }
        hasComposingText = false
        updateSuggestions()
        applyAutoCapIfNeeded()
    }

    private fun performKeyHaptic(view: View) {
        if (!kbPrefs.hapticEnabled) return
        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    private fun showKeyPreview(anchor: View, label: String) {
        if (!kbPrefs.keyPreviewEnabled || label.isEmpty()) return
        showAltPopup(anchor, label)
    }

    private fun handleEnter() {
        val word = getCurrentWordPrefix()
        if (word.isNotEmpty() && !isPasswordField && !isIncognitoField && !isEmailOrUriField) {
            suggestionEngine.learnWordAsync(word, typingLang, allowLearning = true)
        }
        val ic = currentInputConnection ?: return
        if (!isMultiLineField && enterImeAction != EditorInfo.IME_ACTION_NONE && enterImeAction != EditorInfo.IME_ACTION_UNSPECIFIED) {
            ic.performEditorAction(enterImeAction)
        } else {
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
        }
        hasComposingText = false
        updateSuggestions()
    }

    private fun showAltPopup(anchor: View, altText: String) {
        dismissAltPopup()
        val tv = TextView(this).apply {
            text = altText
            setTextColor(colors.accentInk)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(this@TinyAsrImeService.colors.accent)
                cornerRadius = dp(10).toFloat()
            }
            setPadding(dp(12), dp(6), dp(12), dp(6))
            elevation = dp(6).toFloat()
        }
        val pw = PopupWindow(tv, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, false).apply {
            isTouchable = false
            isClippingEnabled = false
        }
        altPopup = pw
        try {
            tv.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            val xOff = (anchor.width - tv.measuredWidth) / 2
            val yOff = -(anchor.height + tv.measuredHeight + dp(6))
            pw.showAsDropDown(anchor, xOff, yOff)
        } catch (_: Exception) {
        }
        val dismiss = Runnable { dismissAltPopup() }
        altDismissRunnable = dismiss
        mainHandler.postDelayed(dismiss, 280L)
    }

    private fun dismissAltPopup() {
        altDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        altDismissRunnable = null
        try {
            altPopup?.dismiss()
        } catch (_: Exception) {
        }
        altPopup = null
    }

    private fun startBackspaceRepeat() {
        stopBackspaceRepeat()
        bsRepeatActive = true
        val runnable = object : Runnable {
            override fun run() {
                if (!bsRepeatActive) return
                handleBackspace()
                mainHandler.postDelayed(this, 55L)
            }
        }
        bsRepeatRunnable = runnable
        mainHandler.postDelayed(runnable, 420L)
    }

    private fun stopBackspaceRepeat() {
        bsRepeatActive = false
        bsRepeatRunnable?.let { mainHandler.removeCallbacks(it) }
        bsRepeatRunnable = null
    }

    private fun makeKeyDrawable(baseColor: Int, radiusPx: Float, isTransparentBase: Boolean = false): StateListDrawable {
        val pressedColor = if (isTransparentBase) {
            KeyboardData.withAlpha(colors.specialInk, 38)
        } else {
            if (KeyboardData.relativeLuminance(baseColor) > 0.35) {
                KeyboardData.blend(baseColor, Color.BLACK, 0.12f)
            } else {
                KeyboardData.blend(baseColor, Color.WHITE, 0.14f)
            }
        }
        val normal = GradientDrawable().apply {
            setColor(baseColor)
            cornerRadius = radiusPx
        }
        val pressed = GradientDrawable().apply {
            setColor(pressedColor)
            cornerRadius = radiusPx
        }
        val sld = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(), normal)
        }
        return if (isTransparentBase) {
            sld
        } else {
            StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), InsetDrawable(pressed, dp(2), dp(2), dp(2), dp(2)))
                addState(intArrayOf(), InsetDrawable(normal, dp(2), dp(2), dp(2), dp(2)))
            }
        }
    }

    private fun computeKeyFontSp(): Float {
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (isLandscape) return 16f
        return (kbPrefs.heightDp / 15.5f).coerceIn(17f, 22f)
    }

    private fun isTalkBackEnabled(): Boolean {
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager ?: return false
        return am.isTouchExplorationEnabled
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).roundToInt()

    // =========================================================================
    // Offline Voice-Typing Logic (Fixed race conditions & stuck status)
    // =========================================================================

    private fun switchMode(mode: VoiceMode) {
        if (currentMode == mode) return
        if (isRecording) stopRecording()
        currentMode = mode
        modelManager.setActiveMode(mode)
        updateMicVisual()
        refreshUiState()
        preloadModelAsync()
    }

    private fun refreshUiState() {
        val status = modelManager.getStatus()
        updateMicVisual()
        waveformView?.setActive(isRecording)
        updateRecordingDimState()
        refreshTopBarMode()

        if (isRecording) {
            recordingStatusText?.text = voiceStatusText.ifBlank { getString(R.string.status_listening) }
            setStatusBanner(visible = false, text = "")
            return
        }

        if (voiceStatusIsTransient && voiceStatusText.isNotEmpty()) {
            setStatusBanner(visible = true, text = voiceStatusText)
            return
        }

        val showWarning = !hasAudioPermission() ||
            !status.vadReady ||
            modelManager.resolveAsrModel(currentMode) == null

        if (showWarning) {
            val warnText = when {
                !hasAudioPermission() -> getString(R.string.status_need_mic_permission)
                !status.vadReady -> getString(R.string.status_missing_vad)
                else -> getString(R.string.status_missing_model)
            }
            setStatusBanner(visible = true, text = warnText)
        } else {
            setStatusBanner(visible = false, text = "")
        }
    }

    private fun setStatusBanner(visible: Boolean, text: String) {
        val banner = statusBanner ?: return
        banner.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) return
        banner.background = GradientDrawable().apply {
            setColor(this@TinyAsrImeService.colors.dangerBg)
            cornerRadius = dp(8).toFloat()
        }
        statusBannerText?.text = text
        statusBannerText?.setTextColor(colors.dangerInk)
    }

    private fun cancelStatusAutoClear() {
        statusClearRunnable?.let { mainHandler.removeCallbacks(it) }
        statusClearRunnable = null
    }

    private fun showVoiceStatus(message: String, isError: Boolean = false, autoClearMs: Long = 0L) {
        cancelStatusAutoClear()
        voiceStatusText = message
        voiceStatusIsError = isError
        voiceStatusIsTransient = true
        refreshUiState()
        if (autoClearMs > 0L) {
            val r = Runnable {
                if (!isRecording && voiceStatusText == message) {
                    voiceStatusIsTransient = false
                    voiceStatusIsError = false
                    voiceStatusText = ""
                    refreshUiState()
                }
            }
            statusClearRunnable = r
            mainHandler.postDelayed(r, autoClearMs)
        }
    }

    private fun toggleRecording() {
        if (isRecording) stopRecording() else startRecording()
    }

    private fun startRecording() {
        flushPendingDownCommit()
        if (!hasAudioPermission()) {
            showVoiceStatus(getString(R.string.status_need_mic_permission), isError = true, autoClearMs = 3500L)
            openSettings()
            return
        }

        val vadFile = modelManager.getFile(ModelKind.VAD)
        if (!modelManager.isReady(ModelKind.VAD)) {
            showVoiceStatus(getString(R.string.status_missing_vad), isError = true, autoClearMs = 3500L)
            openSettings()
            return
        }

        val resolved = modelManager.resolveAsrModel(currentMode)
        if (resolved == null) {
            showVoiceStatus(getString(R.string.status_missing_model), isError = true, autoClearMs = 3500L)
            openSettings()
            return
        }

        val (asrFile, fallbackLang) = resolved
        val useAutoLid = (currentMode == VoiceMode.EN_FA) &&
            modelManager.isReady(ModelKind.EN_FA) &&
            modelManager.isReady(ModelKind.LID)

        val dictation = Dictation(editorGeneration, fallbackLang)
        activeDictation = dictation
        cancelStatusAutoClear()
        voiceStatusText = getString(R.string.status_loading)
        voiceStatusIsError = false
        voiceStatusIsTransient = false
        pendingClipboardValue = null
        refreshUiState()

        var startError: String? = null
        val started = audioRecorder.start(
            onChunk = { samples, count, rms ->
                mainHandler.post {
                    if (activeDictation === dictation) waveformView?.pushLevel(rms)
                }
                try {
                    asrExecutor.execute { processAudioChunk(dictation, samples, count) }
                } catch (_: RejectedExecutionException) {
                }
            },
            onError = { msg ->
                startError = msg
                mainHandler.post {
                    if (activeDictation === dictation) {
                        abortRecording(dictation, msg)
                        asrExecutor.execute { finishEngine(dictation) }
                    }
                }
            }
        )

        if (!started) {
            dictation.cancelled.set(true)
            abortRecording(dictation, startError ?: "خطا در راه‌اندازی میکروفون")
            return
        }

        asrExecutor.execute { openEngine(dictation, asrFile, vadFile, useAutoLid) }
    }

    private fun abortRecording(dictation: Dictation, message: String?) {
        if (activeDictation !== dictation) return
        dictation.cancelled.set(true)
        activeDictation = null
        audioRecorder.stop()
        if (message != null) {
            showVoiceStatus(message, isError = true, autoClearMs = 3500L)
        } else {
            voiceStatusIsTransient = false
            voiceStatusIsError = false
            voiceStatusText = ""
            refreshUiState()
        }
    }

    private fun openEngine(dictation: Dictation, asrFile: File, vadFile: File, useAutoLid: Boolean) {
        if (dictation.cancelled.get()) return
        engineDictation = null
        if (!ensureModelLoaded(asrFile, vadFile)) {
            val err = TinyAsrNative.nativeGetLastError().ifBlank { "unknown" }
            mainHandler.post {
                abortRecording(dictation, getString(R.string.status_load_error, err))
            }
            return
        }
        if (dictation.cancelled.get()) return

        if (useAutoLid) ensureLidLoaded(modelManager.getFile(ModelKind.LID), vadFile)
        awaitingLid = useAutoLid && lidHandle != 0L
        lidCount = 0
        lidNextCheck = LID_MIN_SPEECH

        if (!awaitingLid && !startSessionInternal(dictation.fallbackLang)) {
            val err = TinyAsrNative.nativeGetLastError().ifBlank { "unknown" }
            mainHandler.post {
                abortRecording(dictation, getString(R.string.status_session_error, err))
            }
            return
        }
        if (dictation.cancelled.get()) {
            freeSessionInternal()
            return
        }

        engineDictation = dictation
        val detecting = awaitingLid
        mainHandler.post {
            if (activeDictation !== dictation) return@post
            voiceStatusText = getString(
                if (detecting) R.string.status_detecting_lang else R.string.status_listening
            )
            refreshUiState()
        }
    }

    private fun stopRecording() {
        val dictation = activeDictation ?: return
        dictation.cancelled.set(true)
        activeDictation = null
        audioRecorder.stop()
        updateMicVisual()
        waveformView?.setActive(false)
        showVoiceStatus(getString(R.string.status_finalizing))

        asrExecutor.execute { finishEngine(dictation) }
    }

    private fun finishEngine(dictation: Dictation) {
        if (engineDictation === dictation) {
            if (awaitingLid && lidCount > 0) startSessionFromLidBuffer(dictation)
            awaitingLid = false

            if (sessionHandle != 0L) {
                handleEventsJson(dictation, TinyAsrNative.nativeSessionFinish(sessionHandle))
                freeSessionInternal()
            }
            engineDictation = null
        }

        mainHandler.post {
            if (dictation.editorGeneration == editorGeneration) {
                currentInputConnection?.finishComposingText()
                hasComposingText = false
            }
            // Never clobber an active error message; only clear "finalizing"
            if (!voiceStatusIsError) {
                voiceStatusIsTransient = false
                voiceStatusText = ""
            }
            refreshUiState()
            updateSuggestions()
        }
    }

    private fun preloadModelAsync() {
        val vadFile = modelManager.getFile(ModelKind.VAD)
        val resolved = modelManager.resolveAsrModel(currentMode) ?: return
        if (!vadFile.exists()) return
        asrExecutor.execute { ensureModelLoaded(resolved.first, vadFile) }
    }

    private fun processAudioChunk(dictation: Dictation, samples: FloatArray, count: Int) {
        if (engineDictation !== dictation || dictation.cancelled.get()) return
        if (awaitingLid) {
            val n = minOf(count, lidBuffer.size - lidCount)
            samples.copyInto(lidBuffer, lidCount, 0, n)
            lidCount += n
            if (lidCount >= lidNextCheck) checkLanguage(dictation)
            return
        }
        if (sessionHandle == 0L) return
        handleEventsJson(dictation, TinyAsrNative.nativeSessionPush(sessionHandle, samples, count))
    }

    private fun checkLanguage(dictation: Dictation) {
        val measured = TinyAsrNative.nativeSpeechSamples(lidHandle, lidBuffer, lidCount)
        val speech = if (measured >= 0) measured else lidCount
        if (speech >= LID_MIN_SPEECH || (speech > 0 && lidCount >= LID_MAX_WAIT)) {
            startSessionFromLidBuffer(dictation)
            return
        }
        if (speech == 0 && lidCount > 2 * LID_KEEP_SILENCE) {
            lidBuffer.copyInto(lidBuffer, 0, lidCount - LID_KEEP_SILENCE, lidCount)
            lidCount = LID_KEEP_SILENCE
        }
        lidNextCheck = lidCount + LID_CHECK_STEP
    }

    private fun startSessionFromLidBuffer(dictation: Dictation) {
        val buffered = lidBuffer.copyOf(lidCount)
        lidCount = 0
        awaitingLid = false
        val detected = TinyAsrNative.nativeDetectLanguage(lidHandle, buffered, buffered.size, "en,fa")
            .ifBlank { dictation.fallbackLang }
        mainHandler.post {
            if (activeDictation === dictation) {
                voiceStatusText = getString(R.string.status_listening_lang, detected.uppercase())
                refreshUiState()
            }
        }
        if (startSessionInternal(detected)) {
            handleEventsJson(dictation, TinyAsrNative.nativeSessionPush(sessionHandle, buffered, buffered.size))
        }
    }

    private fun applyGlossaryIfActive(text: String): String =
        if (text.isEmpty() || !glossaryStore.isEnabled()) text else glossaryStore.apply(text)

    private fun deliver(dictation: Dictation, action: (InputConnection) -> Unit) {
        mainHandler.post {
            if (dictation.editorGeneration != editorGeneration) return@post
            currentInputConnection?.let(action)
        }
    }

    private fun handleEventsJson(dictation: Dictation, rawJson: String) {
        if (rawJson.isBlank() || rawJson == "[]") return
        try {
            val events = JSONArray(rawJson)
            for (i in 0 until events.length()) {
                val ev = events.optJSONObject(i) ?: continue
                when (ev.optString("type")) {
                    "commit", "replace" -> {
                        val words = extractWordsText(ev.optJSONArray("words"))
                        if (words.isNotEmpty()) {
                            val processed = applyGlossaryIfActive(words)
                            deliver(dictation) { ic ->
                                ic.commitText("$processed ", 1)
                                hasComposingText = false
                            }
                        }
                    }
                    "partial" -> {
                        val open = extractWordsText(ev.optJSONArray("open"))
                        val tail = extractWordsText(ev.optJSONArray("tail"))
                        val combined = listOf(open, tail).filter { it.isNotEmpty() }.joinToString(" ")
                        val processed = applyGlossaryIfActive(combined)
                        deliver(dictation) { ic ->
                            if (processed.isNotEmpty() || hasComposingText) {
                                ic.setComposingText(processed, 1)
                                hasComposingText = processed.isNotEmpty()
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun extractWordsText(words: JSONArray?): String {
        if (words == null || words.length() == 0) return ""
        val sb = StringBuilder()
        for (i in 0 until words.length()) {
            val w = words.optJSONObject(i) ?: continue
            val t = w.optString("text", "")
            if (t.isEmpty()) continue
            val join = w.optBoolean("join", false)
            if (sb.isNotEmpty() && !join && !t.startsWith(" ")) sb.append(' ')
            sb.append(t)
        }
        return sb.toString().trim()
    }

    private fun ensureModelLoaded(asrFile: File, vadFile: File): Boolean {
        if (modelHandle != 0L && loadedModelPath == asrFile.absolutePath) return true
        freeSessionInternal()
        freeModelInternal()
        TinyAsrNative.nativePinToBigCores()
        val handle = TinyAsrNative.nativeLoadModel(asrFile.absolutePath, vadFile.absolutePath, 0)
        if (handle == 0L) return false
        modelHandle = handle
        loadedModelPath = asrFile.absolutePath
        return true
    }

    private fun ensureLidLoaded(lidFile: File, vadFile: File) {
        if (lidHandle != 0L && loadedLidPath == lidFile.absolutePath) return
        freeLidInternal()
        if (!lidFile.exists()) return
        val handle = TinyAsrNative.nativeLoadLid(lidFile.absolutePath, vadFile.absolutePath)
        if (handle != 0L) {
            lidHandle = handle
            loadedLidPath = lidFile.absolutePath
        }
    }

    private fun startSessionInternal(lang: String): Boolean {
        freeSessionInternal()
        if (modelHandle == 0L) return false
        val handle = TinyAsrNative.nativeSessionNew(modelHandle, lang, 4, false)
        if (handle == 0L) return false
        sessionHandle = handle
        return true
    }

    private fun freeSessionInternal() {
        if (sessionHandle != 0L) {
            TinyAsrNative.nativeSessionFree(sessionHandle)
            sessionHandle = 0L
        }
    }

    private fun freeModelInternal() {
        if (modelHandle != 0L) {
            TinyAsrNative.nativeFreeModel(modelHandle)
            modelHandle = 0L
            loadedModelPath = null
        }
    }

    private fun freeLidInternal() {
        if (lidHandle != 0L) {
            TinyAsrNative.nativeFreeLid(lidHandle)
            lidHandle = 0L
            loadedLidPath = null
        }
    }

    private fun switchToPreviousKeyboard() {
        val switched = try {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && switchToPreviousInputMethod()
        } catch (_: Exception) {
            false
        }
        if (!switched) {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showInputMethodPicker()
        }
    }

    private fun openSettings() {
        val intent = Intent(this, SettingsActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
    }

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private companion object {
        const val LID_MIN_SPEECH = 24_000
        const val LID_MAX_WAIT = 64_000
        const val LID_CHECK_STEP = 8_000
        const val LID_KEEP_SILENCE = 16_000
        const val LID_BUFFER_CAPACITY = 160_000
    }
}
