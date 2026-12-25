package ir.tinyasr.keyboard

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import org.json.JSONArray
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.math.roundToInt

/**
 * Offline Persian & English keyboard + voice-typing InputMethodService
 * powered by TelegramMessenger/TinyASR (GPL-3.0-or-later).
 *
 * UI redesign matching Gboard_Keyboard_Fa_En.html: full FA/EN text typing,
 * numbers, symbols, emoji picker, word suggestions, shift/caps, long-press
 * alt characters, backspace repeat, drag height handle, and 9 light/dark themes.
 * All existing offline TinyASR voice-typing logic is kept intact.
 */
class TinyAsrImeService : InputMethodService() {

    private lateinit var modelManager: ModelManager
    private lateinit var glossaryStore: GlossaryStore
    private lateinit var kbPrefs: KeyboardPrefs
    private val audioRecorder = AudioRecorder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val asrExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "TinyAsr-Inference").apply {
            priority = Thread.MAX_PRIORITY
        }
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

    /** One tap-to-stop recording. Results are delivered only to the editor it was started in. */
    private class Dictation(val editorGeneration: Int, val fallbackLang: String)

    // Recording & voice state (main thread)
    private var activeDictation: Dictation? = null
    private val isRecording: Boolean get() = activeDictation != null
    private var editorGeneration = 0
    private var hasComposingText = false
    private var currentMode: VoiceMode = VoiceMode.FA
    private var activeLangCode: String = "fa"
    private var voiceStatusText: String = ""
    private var voiceStatusIsError: Boolean = false
    private var voiceStatusIsTransient: Boolean = false

    // The dictation that owns the open native session (asrExecutor)
    private var engineDictation: Dictation? = null

    // Keyboard UI state (main thread)
    private enum class KbPanel { LETTERS, SYMBOLS, EMOJI }
    private enum class ShiftState { OFF, ON, CAPS }

    private var typingLang: String = "fa"
    private var kbPanel: KbPanel = KbPanel.LETTERS
    private var shiftState: ShiftState = ShiftState.OFF
    private var emojiCategoryIndex: Int = 0
    private var themePickerOpen: Boolean = false
    private var lastShiftTapMs: Long = 0L

    // Repeat backspace & long-press alt bubble
    private var bsRepeatRunnable: Runnable? = null
    private var bsRepeatActive = false
    private var altPopup: PopupWindow? = null
    private var altDismissRunnable: Runnable? = null
    private var micPulseAnimator: ObjectAnimator? = null

    // Root views
    private var rootFrame: FrameLayout? = null
    private var kbContainer: LinearLayout? = null
    private var statusBanner: LinearLayout? = null
    private var statusText: TextView? = null
    private var waveformView: WaveformView? = null
    private var suggestionContainer: LinearLayout? = null
    private val suggestionButtons = mutableListOf<TextView>()
    private var btnEmojiToggle: ImageButton? = null
    private var btnMic: ImageButton? = null
    private var btnPalette: ImageButton? = null
    private var panelContainer: FrameLayout? = null
    private var themeOverlay: FrameLayout? = null
    private var dragHandleBar: View? = null
    private var topBarView: View? = null

    // Current theme palette cache
    private var colors: ThemeColors = KeyboardData.presets.first().light

    // =========================================================================
    // Lifecycle
    // =========================================================================

    override fun onCreate() {
        super.onCreate()
        modelManager = ModelManager(this)
        glossaryStore = GlossaryStore(this)
        kbPrefs = KeyboardPrefs(this)
        currentMode = modelManager.getActiveMode()
        activeLangCode = modelManager.getBilingualLang()
        typingLang = kbPrefs.typingLang
        colors = kbPrefs.resolveThemeColors()
    }

    override fun onCreateInputView(): View {
        val frame = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setBackgroundColor(Color.TRANSPARENT)
            isSoundEffectsEnabled = false
        }
        rootFrame = frame

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            clipChildren = false
            clipToPadding = false
            setPadding(dp(2), 0, dp(2), dp(6))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(kbPrefs.heightDp)
            ).apply {
                gravity = Gravity.BOTTOM
            }
        }
        kbContainer = container
        frame.addView(container)

        // (No drag handle: matches reference design; height in theme picker)

        // 2. Toolbar (mic / settings / clipboard / emoji / grid)
        val topBar = buildTopBar()
        topBarView = topBar
        container.addView(topBar)

        // 3. Optional voice status strip (hidden when idle & ready)
        val banner = buildStatusBanner()
        statusBanner = banner
        container.addView(banner)

        // 4. Main keyboard panel container (letters / symbols / emoji)
        val panel = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply {
                topMargin = dp(4)
            }
            clipChildren = false
            clipToPadding = false
        }
        panelContainer = panel
        container.addView(panel)

        // 5. Theme picker overlay (shown on palette button tap)
        val overlay = FrameLayout(this).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.argb(115, 0, 0, 0))
            setOnClickListener {
                themePickerOpen = false
                overlayVisibility()
            }
        }
        themeOverlay = overlay
        frame.addView(overlay)

        applyThemeToChrome()
        rebuildKeyboardPanel()
        updateSuggestions()
        refreshUiState()
        return frame
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        if (restarting) hasComposingText = false else onEditorChanged()
    }

    override fun onFinishInput() {
        onEditorChanged()
        super.onFinishInput()
    }

    private fun onEditorChanged() {
        if (isRecording) stopRecording()
        stopBackspaceRepeat()
        dismissAltPopup()
        editorGeneration++
        hasComposingText = false
        if (shiftState == ShiftState.ON) {
            shiftState = ShiftState.OFF
            if (kbPanel == KbPanel.LETTERS) rebuildKeyboardPanel()
        }
        updateSuggestions()
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        currentMode = modelManager.getActiveMode()
        activeLangCode = if (currentMode == VoiceMode.FA) "fa" else modelManager.getBilingualLang()
        typingLang = kbPrefs.typingLang
        colors = kbPrefs.resolveThemeColors()
        glossaryStore.invalidateCache()
        themePickerOpen = false
        overlayVisibility()
        applyKeyboardHeight(kbPrefs.heightDp)
        applyThemeToChrome()
        rebuildKeyboardPanel()
        updateSuggestions()
        refreshUiState()
        syncModelsInBackground()
    }

    private fun syncModelsInBackground() {
        asrExecutor.execute {
            if (modelManager.syncFromExternalDropDir() > 0) {
                mainHandler.post { refreshUiState() }
            }
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        stopBackspaceRepeat()
        dismissAltPopup()
        stopMicPulse()
        if (isRecording) {
            stopRecording()
        }
        themePickerOpen = false
        overlayVisibility()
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
        if (!isRecording && kbPanel != KbPanel.EMOJI) {
            updateSuggestions()
        }
    }

    override fun onDestroy() {
        stopBackspaceRepeat()
        dismissAltPopup()
        stopMicPulse()
        stopRecording()
        asrExecutor.execute {
            freeSessionInternal()
            freeModelInternal()
            freeLidInternal()
        }
        asrExecutor.shutdown()
        super.onDestroy()
    }

    // =========================================================================
    // UI Builders (Gboard_Keyboard_Fa_En.html design)
    // =========================================================================

    private fun buildHandleBar(): View {
        val wrapper = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(20)
            )
        }
        val pill = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(56), dp(5)).apply {
                gravity = Gravity.CENTER
            }
        }
        dragHandleBar = pill
        wrapper.addView(pill)

        var startRawY = 0f
        var startHeightPx = 0
        wrapper.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawY = event.rawY
                    startHeightPx = kbContainer?.layoutParams?.height ?: dp(kbPrefs.heightDp)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val deltaY = startRawY - event.rawY
                    val targetPx = (startHeightPx + deltaY)
                        .roundToInt()
                        .coerceIn(dp(KeyboardPrefs.MIN_HEIGHT_DP), dp(KeyboardPrefs.MAX_HEIGHT_DP))
                    kbContainer?.layoutParams = kbContainer?.layoutParams?.apply {
                        height = targetPx
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val currentPx = kbContainer?.layoutParams?.height ?: dp(kbPrefs.heightDp)
                    val newDp = (currentPx / resources.displayMetrics.density)
                        .roundToInt()
                        .coerceIn(KeyboardPrefs.MIN_HEIGHT_DP, KeyboardPrefs.MAX_HEIGHT_DP)
                    kbPrefs.heightDp = newDp
                    true
                }
                else -> false
            }
        }
        return wrapper
    }

    private fun buildTopBar(): View {
        val isFa = typingLang == "fa"
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            // FA: mic on the left, grid on the right. EN: mirrored (reference screenshots).
            layoutDirection = if (isFa) View.LAYOUT_DIRECTION_LTR else View.LAYOUT_DIRECTION_RTL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(52)
            )
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply { setColor(Color.parseColor("#2b2b2b")) }
            isSoundEffectsEnabled = false
        }

        fun spacer() = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }

        // Mic in a gray circle (voice typing)
        val micBtn = createCircleIconButton(R.drawable.ic_mic, getString(R.string.cd_mic)) {
            toggleRecording()
        }
        micBtn.setOnLongClickListener {
            switchMode(if (currentMode == VoiceMode.FA) VoiceMode.EN_FA else VoiceMode.FA)
            true
        }
        btnMic = micBtn
        row.addView(micBtn)
        row.addView(spacer())

        // Settings
        row.addView(createToolbarIconButton(R.drawable.ic_settings, getString(R.string.cd_settings)) {
            openSettings()
        })
        row.addView(spacer())

        // Clipboard (paste)
        row.addView(createToolbarIconButton(R.drawable.ic_clipboard, getString(R.string.cd_clipboard)) {
            pasteFromClipboard()
        })
        row.addView(spacer())

        // Emoji
        val emojiBtn = createToolbarIconButton(R.drawable.ic_emoji, getString(R.string.cd_emoji)) {
            kbPanel = if (kbPanel == KbPanel.EMOJI) KbPanel.LETTERS else KbPanel.EMOJI
            rebuildKeyboardPanel()
            applyThemeToChrome()
        }
        btnEmojiToggle = emojiBtn
        row.addView(emojiBtn)
        row.addView(spacer())

        // Grid menu (theme picker)
        val gridBtn = createToolbarIconButton(R.drawable.ic_grid, getString(R.string.cd_palette)) {
            themePickerOpen = !themePickerOpen
            if (themePickerOpen) buildThemePickerContent()
            overlayVisibility()
        }
        btnPalette = gridBtn
        row.addView(gridBtn)

        return row
    }

    private fun createToolbarIconButton(iconRes: Int, cd: String, onClick: (View) -> Unit): ImageButton {
        return ImageButton(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            setImageResource(iconRes)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(9), dp(9), dp(9), dp(9))
            contentDescription = cd
            background = makeKeyDrawable(Color.TRANSPARENT, dp(999).toFloat(), isTransparentBase = true)
            imageTintList = ColorStateList.valueOf(Color.parseColor("#c8c8c8"))
            isSoundEffectsEnabled = false
            setOnClickListener(onClick)
        }
    }

    private fun pasteFromClipboard() {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            val clip: ClipData? = cm.primaryClip
            if (clip != null && clip.itemCount > 0) {
                val text = clip.getItemAt(0).coerceToText(this)?.toString()
                if (!text.isNullOrEmpty()) commitTypedText(text)
            }
        } catch (_: Exception) {
        }
    }

    private fun createCircleIconButton(iconRes: Int, cd: String, onClick: (View) -> Unit): ImageButton {
        return ImageButton(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            setImageResource(iconRes)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(9), dp(9), dp(9), dp(9))
            contentDescription = cd
            background = makeKeyDrawable(Color.parseColor("#5a5a5a"), dp(999).toFloat())
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            isSoundEffectsEnabled = false
            setOnClickListener(onClick)
        }
    }

    private fun buildStatusBanner(): LinearLayout {
        val banner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(30)
            ).apply {
                topMargin = dp(4)
                marginStart = dp(4)
                marginEnd = dp(4)
            }
            setPadding(dp(12), 0, dp(10), 0)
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER_VERTICAL
        }
        statusText = tv
        banner.addView(tv)

        val wf = WaveformView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(72), dp(22)).apply {
                marginStart = dp(8)
            }
            visibility = View.GONE
        }
        waveformView = wf
        banner.addView(wf)

        return banner
    }

    private fun applyThemeToChrome() {
        kbContainer?.background = GradientDrawable().apply { setColor(this@TinyAsrImeService.colors.bg) }
        btnEmojiToggle?.apply {
            setImageResource(if (kbPanel == KbPanel.EMOJI) R.drawable.ic_keyboard else R.drawable.ic_emoji)
            background = makeKeyDrawable(Color.TRANSPARENT, dp(999).toFloat(), isTransparentBase = true)
            imageTintList = ColorStateList.valueOf(Color.parseColor("#c8c8c8"))
        }
        btnPalette?.apply {
            background = makeKeyDrawable(Color.TRANSPARENT, dp(999).toFloat(), isTransparentBase = true)
            imageTintList = ColorStateList.valueOf(Color.parseColor("#c8c8c8"))
        }
        updateMicVisual()
    }

    private fun updateMicVisual() {
        val mic = btnMic ?: return
        val keyInk = KeyboardData.inkFor(colors.key)
        if (isRecording) {
            mic.background = makeKeyDrawable(Color.parseColor("#ba1a1a"), dp(999).toFloat())
            mic.imageTintList = ColorStateList.valueOf(Color.WHITE)
            startMicPulse()
        } else {
            stopMicPulse()
            mic.background = makeKeyDrawable(Color.parseColor("#5a5a5a"), dp(999).toFloat())
            mic.imageTintList = ColorStateList.valueOf(Color.WHITE)
        }
    }

    private fun startMicPulse() {
        val mic = btnMic ?: return
        if (micPulseAnimator?.isRunning == true) return
        micPulseAnimator = ObjectAnimator.ofFloat(mic, View.ALPHA, 1f, 0.72f).apply {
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

    private fun applyKeyboardHeight(heightDp: Int) {
        kbContainer?.layoutParams = kbContainer?.layoutParams?.apply {
            height = dp(heightDp)
        }
    }

    private fun overlayVisibility() {
        themeOverlay?.visibility = if (themePickerOpen) View.VISIBLE else View.GONE
    }

    // =========================================================================
    // Keyboard Panel Rendering (Letters / Symbols / Emoji)
    // =========================================================================

    private fun rebuildKeyboardPanel() {
        val container = panelContainer ?: return
        container.removeAllViews()
        when (kbPanel) {
            KbPanel.LETTERS -> container.addView(buildLettersPanel())
            KbPanel.SYMBOLS -> container.addView(buildSymbolsPanel())
            KbPanel.EMOJI -> container.addView(buildEmojiPanel())
        }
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

        // Numbers row (0.72 weight)
        val numRow = createKeyRow(0.72f)
        for (digit in numbers) {
            numRow.addView(createSimpleTextKey(digit, 1f, keySizeSp - 3f))
        }
        col.addView(numRow)

        // Letter rows (1.0 weight)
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
                r.addView(createBackspaceKey(if (isFa) 1.15f else 1.4f))
            }
            col.addView(r)
        }

        // Bottom row (0.95 weight)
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
        }

        val isFa = typingLang == "fa"
        val rows = if (isFa) KeyboardData.faSymbols else KeyboardData.enSymbols
        val keySizeSp = computeKeyFontSp()

        rows.forEachIndexed { rowIdx, symbols ->
            val r = createKeyRow(1f)
            if (rowIdx == 2) {
                r.addView(
                    createSpecialTextKey(
                        label = if (isFa) "الفبا" else "ABC",
                        weight = 1.5f,
                        textSizeSp = keySizeSp - 3f
                    ) {
                        kbPanel = KbPanel.LETTERS
                        rebuildKeyboardPanel()
                    }
                )
            }
            for (sym in symbols) {
                r.addView(createSimpleTextKey(sym, 1f, keySizeSp))
            }
            if (rowIdx == 2) {
                r.addView(createBackspaceKey(1.5f))
            }
            col.addView(r)
        }

        col.addView(buildBottomRow(keySizeSp))
        return col
    }

    private fun buildBottomRow(keySizeSp: Float): LinearLayout {
        val isFa = typingLang == "fa"
        val row = createKeyRow(0.95f)

        // Symbols / Alpha toggle: gray pill (?123 / ?۱۲۳)
        val symLabel = if (kbPanel == KbPanel.SYMBOLS) {
            if (isFa) "الفبا" else "ABC"
        } else {
            if (isFa) "?۱۲۳" else "?123"
        }
        row.addView(
            createSpecialTextKey(symLabel, 1.35f, keySizeSp - 4f) {
                kbPanel = if (kbPanel == KbPanel.SYMBOLS) KbPanel.LETTERS else KbPanel.SYMBOLS
                rebuildKeyboardPanel()
            }
        )

        // Emoji + comma key (tap: emoji panel, long-press: comma)
        row.addView(createEmojiCommaKey(0.75f, isFa))

        // Globe (language switch)
        row.addView(createGlobeKey(0.85f, if (isFa) "EN" else "FA"))

        // Space pill with language name
        row.addView(createSpaceKey(3.4f, if (isFa) getString(R.string.label_space_fa) else getString(R.string.label_space_en)))

        if (isFa) {
            // Cursor move key (FA screenshot only)
            row.addView(createCursorKey(0.85f))
        }

        // Period
        row.addView(createSimpleTextKey(".", 0.7f, keySizeSp))

        // Enter: dark-blue pill
        row.addView(createEnterKey(1.35f))

        return row
    }

    private fun createEmojiCommaKey(weight: Float, isFa: Boolean): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = keyMarginParams(weight)
            background = makeKeyDrawable(Color.TRANSPARENT, dp(14).toFloat(), isTransparentBase = true)
            contentDescription = getString(R.string.cd_emoji)
            isClickable = true
            isSoundEffectsEnabled = false
        }
        box.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_emoji)
            imageTintList = ColorStateList.valueOf(Color.parseColor("#e8e8e8"))
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
        })
        box.addView(TextView(this).apply {
            text = if (isFa) "،" else ","
            setTextColor(Color.parseColor("#e8e8e8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            includeFontPadding = false
        })
        box.setOnClickListener {
            kbPanel = if (kbPanel == KbPanel.EMOJI) KbPanel.LETTERS else KbPanel.EMOJI
            rebuildKeyboardPanel()
            applyThemeToChrome()
        }
        box.setOnLongClickListener {
            commitTypedText(if (isFa) "،" else ",")
            true
        }
        return box
    }

    private fun createCursorKey(weight: Float): View {
        return ImageButton(this).apply {
            layoutParams = keyMarginParams(weight)
            background = makeKeyDrawable(Color.TRANSPARENT, dp(14).toFloat(), isTransparentBase = true)
            setImageResource(R.drawable.ic_cursor_move)
            imageTintList = ColorStateList.valueOf(Color.parseColor("#e8e8e8"))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(6), dp(10), dp(6), dp(10))
            contentDescription = getString(R.string.cd_cursor)
            isSoundEffectsEnabled = false
            setOnTouchListener { v, event ->
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    val keyCode = if (event.x < v.width / 2f) {
                        KeyEvent.KEYCODE_DPAD_LEFT
                    } else {
                        KeyEvent.KEYCODE_DPAD_RIGHT
                    }
                    currentInputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
                    currentInputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
                    v.performClick()
                }
                true
            }
        }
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

        val isFa = typingLang == "fa"

        // Category tabs
        val catRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(40)
            ).apply {
                bottomMargin = dp(4)
            }
        }
        KeyboardData.emojiCategories.forEachIndexed { idx, cat ->
            val selected = idx == emojiCategoryIndex
            val tab = TextView(this).apply {
                text = cat.icon
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                gravity = Gravity.CENTER
                contentDescription = cat.nameFa
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    marginStart = dp(2)
                    marginEnd = dp(2)
                }
                background = makeKeyDrawable(
                    if (selected) colors.special else Color.TRANSPARENT,
                    dp(999).toFloat(),
                    isTransparentBase = !selected
                )
                setOnClickListener {
                    performKeyHaptic(this)
                    emojiCategoryIndex = idx
                    rebuildKeyboardPanel()
                }
            }
            catRow.addView(tab)
        }
        col.addView(catRow)

        // Scrollable 8-column emoji grid
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply {
                bottomMargin = dp(6)
            }
            background = GradientDrawable().apply {
                setColor(KeyboardData.withAlpha(this@TinyAsrImeService.colors.key, 102)) // ~40%
                cornerRadius = dp(16).toFloat()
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
        val items = KeyboardData.emojiCategories.getOrElse(emojiCategoryIndex) {
            KeyboardData.emojiCategories.first()
        }.items
        val cols = 8
        items.chunked(cols).forEach { chunk ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(42)
                )
            }
            for (emoji in chunk) {
                val cell = TextView(this).apply {
                    text = emoji
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                    background = makeKeyDrawable(Color.TRANSPARENT, dp(10).toFloat(), isTransparentBase = true)
                    setOnClickListener {
                        performKeyHaptic(this)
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

        // Bottom row: Back to keyboard (2.0), Space (3.0), Backspace (1.4)
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(46)
            )
            setPadding(dp(2), 0, dp(2), 0)
        }
        val backBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 2.0f).apply {
                marginEnd = dp(4)
            }
            background = makeKeyDrawable(colors.special, dp(14).toFloat())
            val icon = ImageView(this@TinyAsrImeService).apply {
                setImageResource(R.drawable.ic_keyboard)
                imageTintList = ColorStateList.valueOf(KeyboardData.inkFor(colors.special))
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply {
                    marginEnd = dp(6)
                }
            }
            val label = TextView(this@TinyAsrImeService).apply {
                text = getString(R.string.label_back_to_keyboard)
                setTextColor(KeyboardData.inkFor(colors.special))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTypeface(null, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            addView(icon)
            addView(label)
            setOnClickListener {
                performKeyHaptic(this)
                kbPanel = KbPanel.LETTERS
                rebuildKeyboardPanel()
                applyThemeToChrome()
            }
        }
        bottom.addView(backBtn)
        bottom.addView(createSpaceKey(3.0f, if (isFa) getString(R.string.label_space_fa) else getString(R.string.label_space_en)))
        bottom.addView(createBackspaceKey(1.4f))
        col.addView(bottom)

        return col
    }

    // =========================================================================
    // Key Factories
    // =========================================================================

    private fun createKeyRow(weight: Float): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                weight
            ).apply {
                topMargin = dp(5)
            }
            setPadding(dp(2), 0, dp(2), 0)
            clipChildren = false
            clipToPadding = false
        }
    }

    private fun keyMarginParams(weight: Float): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight).apply {
            marginStart = dp(2)
            marginEnd = dp(2)
        }
    }

    private fun createLetterKey(spec: KeySpec, isFa: Boolean, textSizeSp: Float): View {
        val shiftedAlt = shiftState != ShiftState.OFF && spec.alt != null
        val displayMain = when {
            isFa -> if (shiftedAlt) spec.alt!! else spec.main
            shiftState != ShiftState.OFF -> spec.main.uppercase()
            else -> spec.main
        }
        val keyInk = Color.parseColor("#f2f2f2")

        val cell = FrameLayout(this).apply {
            layoutParams = keyMarginParams(1f)
            background = makeKeyDrawable(Color.TRANSPARENT, dp(14).toFloat(), isTransparentBase = true)
            isSoundEffectsEnabled = false
            isClickable = true
            isFocusable = false
            contentDescription = if (spec.alt != null) "$displayMain (${spec.alt})" else displayMain
        }

        val mainTv = TextView(this).apply {
            text = displayMain
            setTextColor(keyInk)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
            setTypeface(null, Typeface.NORMAL)
            gravity = Gravity.CENTER
            includeFontPadding = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        cell.addView(mainTv)

        var longPressed = false
        val longPressRunnable = Runnable {
            val alt = spec.alt ?: return@Runnable
            longPressed = true
            performKeyHaptic(cell)
            showAltPopup(cell, alt)
            commitTypedText(alt)
            if (shiftState == ShiftState.ON) {
                shiftState = ShiftState.OFF
                rebuildKeyboardPanel()
            }
        }

        cell.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    longPressed = false
                    if (spec.alt != null) {
                        mainHandler.postDelayed(longPressRunnable, 380L)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    v.isPressed = false
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (!longPressed) {
                        performKeyHaptic(v)
                        commitTypedText(displayMain)
                        if (shiftState == ShiftState.ON) {
                            shiftState = ShiftState.OFF
                            rebuildKeyboardPanel()
                        }
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    mainHandler.removeCallbacks(longPressRunnable)
                    true
                }
                else -> false
            }
        }

        return cell
    }

    private fun createSimpleTextKey(label: String, weight: Float, textSizeSp: Float): View {
        val keyInk = Color.parseColor("#f2f2f2")
        return TextView(this).apply {
            text = label
            setTextColor(keyInk)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
            gravity = Gravity.CENTER
            includeFontPadding = false
            layoutParams = keyMarginParams(weight)
            background = makeKeyDrawable(Color.TRANSPARENT, dp(14).toFloat(), isTransparentBase = true)
            isSoundEffectsEnabled = false
            setOnClickListener {
                commitTypedText(label)
            }
        }
    }

    private fun createSpecialTextKey(
        label: String,
        weight: Float,
        textSizeSp: Float,
        onClick: () -> Unit
    ): View {
        return TextView(this).apply {
            text = label
            setTextColor(Color.parseColor("#f2f2f2"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
            setTypeface(null, Typeface.NORMAL)
            gravity = Gravity.CENTER
            includeFontPadding = false
            layoutParams = keyMarginParams(weight)
            background = makeKeyDrawable(Color.parseColor("#7a7a7a"), dp(999).toFloat())
            isSoundEffectsEnabled = false
            setOnClickListener {
                performKeyHaptic(this)
                onClick()
            }
        }
    }

    private fun createSpaceKey(weight: Float, label: String): View {
        return TextView(this).apply {
            text = label
            setTextColor(Color.parseColor("#f2f2f2"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(null, Typeface.NORMAL)
            gravity = Gravity.CENTER
            contentDescription = getString(R.string.key_space)
            layoutParams = keyMarginParams(weight)
            background = makeKeyDrawable(Color.parseColor("#7a7a7a"), dp(999).toFloat())
            isSoundEffectsEnabled = false
            setOnClickListener {
                commitTypedText(" ")
            }
        }
    }

    private fun createShiftKey(weight: Float): View {
        val active = shiftState != ShiftState.OFF
        val bg = if (active) Color.parseColor("#5a5a5a") else Color.TRANSPARENT
        val ink = Color.parseColor("#e8e8e8")
        return ImageButton(this).apply {
            layoutParams = keyMarginParams(weight)
            background = makeKeyDrawable(bg, dp(14).toFloat(), isTransparentBase = !active)
            isSoundEffectsEnabled = false
            setImageResource(if (shiftState == ShiftState.CAPS) R.drawable.ic_shift_filled else R.drawable.ic_shift)
            imageTintList = ColorStateList.valueOf(ink)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            contentDescription = getString(R.string.cd_shift)
            setOnClickListener {
                performKeyHaptic(this)
                val now = System.currentTimeMillis()
                shiftState = if (now - lastShiftTapMs < 350L) {
                    ShiftState.CAPS
                } else {
                    if (shiftState == ShiftState.OFF) ShiftState.ON else ShiftState.OFF
                }
                lastShiftTapMs = now
                rebuildKeyboardPanel()
            }
        }
    }

    private fun createBackspaceKey(weight: Float): View {
        val ink = Color.parseColor("#e8e8e8")
        val btn = ImageButton(this).apply {
            layoutParams = keyMarginParams(weight)
            background = makeKeyDrawable(Color.TRANSPARENT, dp(14).toFloat(), isTransparentBase = true)
            isSoundEffectsEnabled = false
            setImageResource(R.drawable.ic_backspace)
            imageTintList = ColorStateList.valueOf(ink)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            contentDescription = getString(R.string.cd_backspace)
        }
        btn.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    performKeyHaptic(v)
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

    private fun createGlobeKey(weight: Float, nextLangCode: String): View {
        val btn = ImageButton(this).apply {
            layoutParams = keyMarginParams(weight)
            background = makeKeyDrawable(Color.TRANSPARENT, dp(14).toFloat(), isTransparentBase = true)
            setImageResource(R.drawable.ic_globe)
            imageTintList = ColorStateList.valueOf(Color.parseColor("#e8e8e8"))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            contentDescription = getString(R.string.cd_globe)
            isSoundEffectsEnabled = false
        }
        btn.setOnClickListener { toggleTypingLanguage() }
        btn.setOnLongClickListener {
            switchToPreviousKeyboard()
            true
        }
        return btn
    }

    private fun createEnterKey(weight: Float): View {
        return ImageButton(this).apply {
            layoutParams = keyMarginParams(weight)
            background = makeKeyDrawable(Color.parseColor("#0b4f6c"), dp(999).toFloat())
            isSoundEffectsEnabled = false
            setImageResource(if (typingLang == "fa") R.drawable.ic_enter_rtl else R.drawable.ic_enter)
            val ink = Color.WHITE
            imageTintList = ColorStateList.valueOf(ink)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            contentDescription = getString(R.string.cd_enter)
            setOnClickListener {
                performKeyHaptic(this)
                handleEnter()
            }
        }
    }

    // =========================================================================
    // Theme Picker Overlay
    // =========================================================================

    private fun buildThemePickerContent() {
        val overlay = themeOverlay ?: return
        overlay.removeAllViews()

        val isDark = kbPrefs.isDark
        val surface = if (isDark) Color.parseColor("#1f1b24") else Color.WHITE
        val surface2 = if (isDark) Color.parseColor("#2e2836") else Color.parseColor("#f2edf7")
        val ink = if (isDark) Color.parseColor("#f2eef7") else Color.parseColor("#211d2b")
        val muted = if (isDark) Color.parseColor("#b5adc2") else Color.parseColor("#6b6378")
        val primary = colors.accent
        val primaryInk = KeyboardData.inkFor(primary)

        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.BOTTOM
            }
            background = GradientDrawable().apply {
                setColor(surface)
                cornerRadii = floatArrayOf(
                    dp(28).toFloat(), dp(28).toFloat(),
                    dp(28).toFloat(), dp(28).toFloat(),
                    0f, 0f, 0f, 0f
                )
            }
            setPadding(dp(16), dp(14), dp(16), dp(16))
            isClickable = true
        }

        // Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        header.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_palette)
            imageTintList = ColorStateList.valueOf(primary)
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(8) }
        })
        header.addView(TextView(this).apply {
            text = getString(R.string.theme_picker_title)
            setTextColor(ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        // Reset button
        header.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = makeKeyDrawable(surface2, dp(999).toFloat())
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            addView(ImageView(this@TinyAsrImeService).apply {
                setImageResource(R.drawable.ic_reset)
                imageTintList = ColorStateList.valueOf(ink)
                layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(4) }
            })
            addView(TextView(this@TinyAsrImeService).apply {
                text = getString(R.string.theme_reset)
                setTextColor(ink)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTypeface(null, Typeface.BOLD)
            })
            setOnClickListener {
                performKeyHaptic(this)
                kbPrefs.resetTheme()
                colors = kbPrefs.resolveThemeColors()
                applyKeyboardHeight(kbPrefs.heightDp)
                applyThemeToChrome()
                rebuildKeyboardPanel()
                buildThemePickerContent()
            }
        })
        // Close button
        header.addView(ImageButton(this).apply {
            setImageResource(R.drawable.ic_close)
            imageTintList = ColorStateList.valueOf(ink)
            background = makeKeyDrawable(surface2, dp(999).toFloat())
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            contentDescription = getString(R.string.btn_close)
            setOnClickListener {
                themePickerOpen = false
                overlayVisibility()
            }
        })
        sheet.addView(header)

        // Light / Dark segmented toggle
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(36)
            ).apply { bottomMargin = dp(10) }
        }
        fun modePill(label: String, iconRes: Int, selected: Boolean, darkTarget: Boolean): View {
            return LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    marginStart = dp(3)
                    marginEnd = dp(3)
                }
                background = makeKeyDrawable(if (selected) primary else surface2, dp(999).toFloat())
                addView(ImageView(this@TinyAsrImeService).apply {
                    setImageResource(iconRes)
                    imageTintList = ColorStateList.valueOf(if (selected) primaryInk else ink)
                    layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(6) }
                })
                addView(TextView(this@TinyAsrImeService).apply {
                    text = label
                    setTextColor(if (selected) primaryInk else ink)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTypeface(null, Typeface.BOLD)
                })
                setOnClickListener {
                    performKeyHaptic(this)
                    kbPrefs.isDark = darkTarget
                    colors = kbPrefs.resolveThemeColors()
                    applyThemeToChrome()
                    rebuildKeyboardPanel()
                    buildThemePickerContent()
                }
            }
        }
        modeRow.addView(modePill(getString(R.string.theme_mode_light), R.drawable.ic_sun, !isDark, false))
        modeRow.addView(modePill(getString(R.string.theme_mode_dark), R.drawable.ic_moon, isDark, true))
        sheet.addView(modeRow)

        // Preset themes 3x3 grid
        sheet.addView(TextView(this).apply {
            text = getString(R.string.theme_presets_label)
            setTextColor(muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        })

        KeyboardData.presets.chunked(3).forEach { rowPresets ->
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            }
            for (preset in rowPresets) {
                val pal = if (isDark) preset.dark else preset.light
                val selected = kbPrefs.themeId == preset.id
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(3)
                        marginEnd = dp(3)
                    }
                    background = GradientDrawable().apply {
                        setColor(surface2)
                        cornerRadius = dp(16).toFloat()
                        if (selected) setStroke(dp(2), primary)
                    }
                    setPadding(dp(5), dp(5), dp(5), dp(4))
                    setOnClickListener {
                        performKeyHaptic(this)
                        kbPrefs.themeId = preset.id
                        colors = kbPrefs.resolveThemeColors()
                        applyThemeToChrome()
                        rebuildKeyboardPanel()
                        buildThemePickerContent()
                    }
                }
                // Mini preview
                val preview = FrameLayout(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(30)
                    )
                    background = GradientDrawable().apply {
                        setColor(pal.bg)
                        cornerRadius = dp(10).toFloat()
                    }
                    setPadding(dp(4), dp(4), dp(4), dp(4))
                }
                val pCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutDirection = View.LAYOUT_DIRECTION_LTR
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
                val topMini = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                        bottomMargin = dp(2)
                    }
                }
                repeat(4) {
                    topMini.addView(View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                            marginStart = dp(1)
                            marginEnd = dp(1)
                        }
                        background = GradientDrawable().apply {
                            setColor(pal.key)
                            cornerRadius = dp(3).toFloat()
                        }
                    })
                }
                val botMini = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                }
                botMini.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                        marginEnd = dp(1)
                    }
                    background = GradientDrawable().apply {
                        setColor(pal.special)
                        cornerRadius = dp(3).toFloat()
                    }
                })
                botMini.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 2f).apply {
                        marginStart = dp(1)
                        marginEnd = dp(1)
                    }
                    background = GradientDrawable().apply {
                        setColor(pal.key)
                        cornerRadius = dp(999).toFloat()
                    }
                })
                botMini.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                        marginStart = dp(1)
                    }
                    background = GradientDrawable().apply {
                        setColor(pal.accent)
                        cornerRadius = dp(3).toFloat()
                    }
                })
                pCol.addView(topMini)
                pCol.addView(botMini)
                preview.addView(pCol)

                if (selected) {
                    preview.addView(ImageView(this).apply {
                        setImageResource(R.drawable.ic_check)
                        imageTintList = ColorStateList.valueOf(primaryInk)
                        background = GradientDrawable().apply {
                            setColor(primary)
                            cornerRadius = dp(999).toFloat()
                        }
                        setPadding(dp(2), dp(2), dp(2), dp(2))
                        layoutParams = FrameLayout.LayoutParams(dp(16), dp(16)).apply {
                            gravity = Gravity.TOP or Gravity.START
                        }
                    })
                }
                card.addView(preview)
                card.addView(TextView(this).apply {
                    text = preset.nameFa
                    setTextColor(ink)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setTypeface(null, Typeface.BOLD)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(2) }
                })
                r.addView(card)
            }
            sheet.addView(r)
        }

        // Height slider
        val heightLabelRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        val heightValTv = TextView(this).apply {
            text = "${kbPrefs.heightDp}dp"
            setTextColor(muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        heightLabelRow.addView(TextView(this).apply {
            text = getString(R.string.theme_height_label)
            setTextColor(muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        heightLabelRow.addView(heightValTv)
        sheet.addView(heightLabelRow)

        sheet.addView(SeekBar(this).apply {
            max = KeyboardPrefs.MAX_HEIGHT_DP - KeyboardPrefs.MIN_HEIGHT_DP
            progress = kbPrefs.heightDp - KeyboardPrefs.MIN_HEIGHT_DP
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    val h = KeyboardPrefs.MIN_HEIGHT_DP + progress
                    heightValTv.text = "${h}dp"
                    if (fromUser) {
                        kbPrefs.heightDp = h
                        applyKeyboardHeight(h)
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })

        // Open SettingsActivity button (models & glossary)
        sheet.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = makeKeyDrawable(surface2, dp(14).toFloat())
            setPadding(dp(12), dp(9), dp(12), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            addView(ImageView(this@TinyAsrImeService).apply {
                setImageResource(R.drawable.ic_settings)
                imageTintList = ColorStateList.valueOf(primary)
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(8) }
            })
            addView(TextView(this@TinyAsrImeService).apply {
                text = getString(R.string.theme_open_settings)
                setTextColor(ink)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(null, Typeface.BOLD)
            })
            setOnClickListener {
                themePickerOpen = false
                overlayVisibility()
                openSettings()
            }
        })

        overlay.addView(sheet)
    }

    // =========================================================================
    // Typing Helpers (Suggestions, Language Toggle, Popup, Backspace Repeat)
    // =========================================================================

    private fun toggleTypingLanguage() {
        typingLang = if (typingLang == "fa") "en" else "fa"
        kbPrefs.typingLang = typingLang
        shiftState = ShiftState.OFF
        if (kbPanel == KbPanel.EMOJI) kbPanel = KbPanel.LETTERS

        // Keep voice mode aligned safely when switching typing language
        if (!isRecording) {
            val targetMode = if (typingLang == "fa") VoiceMode.FA else VoiceMode.EN_FA
            if (currentMode != targetMode) {
                currentMode = targetMode
                modelManager.setActiveMode(targetMode)
                activeLangCode = if (targetMode == VoiceMode.FA) "fa" else "en"
                if (targetMode == VoiceMode.EN_FA) modelManager.setBilingualLang("en")
                preloadModelAsync()
            }
        }

        // Rebuild toolbar so its direction mirrors the new language.
        val container = kbContainer
        val oldBar = topBarView
        if (container != null && oldBar != null) {
            val idx = container.indexOfChild(oldBar)
            container.removeView(oldBar)
            val newBar = buildTopBar()
            topBarView = newBar
            container.addView(newBar, if (idx >= 0) idx else 0)
        }
        applyThemeToChrome()
        rebuildKeyboardPanel()
        updateSuggestions()
        refreshUiState()
    }

    private fun commitTypedText(text: String) {
        hasComposingText = false
        currentInputConnection?.commitText(text, 1)
        updateSuggestions()
    }

    private fun getCurrentWordPrefix(): String {
        val ic = currentInputConnection ?: return ""
        val before = ic.getTextBeforeCursor(40, 0)?.toString() ?: return ""
        val parts = before.split(Regex("[\\s\\n]+"))
        return parts.lastOrNull() ?: ""
    }

    private fun updateSuggestions() {
        val prefix = getCurrentWordPrefix()
        val list = KeyboardData.suggestionsFor(prefix, typingLang)
        suggestionButtons.forEachIndexed { idx, tv ->
            tv.text = list.getOrElse(idx) { "" }
        }
    }

    private fun applySuggestion(word: String) {
        if (word.isEmpty()) return
        val ic = currentInputConnection ?: return
        val prefix = getCurrentWordPrefix()
        ic.beginBatchEdit()
        if (prefix.isNotEmpty()) {
            ic.deleteSurroundingText(prefix.length, 0)
        }
        ic.commitText("$word ", 1)
        ic.endBatchEdit()
        hasComposingText = false
        updateSuggestions()
    }

    private fun showAltPopup(anchor: View, altText: String) {
        dismissAltPopup()
        val tv = TextView(this).apply {
            text = altText
            setTextColor(KeyboardData.inkFor(colors.accent))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(this@TinyAsrImeService.colors.accent)
                cornerRadius = dp(12).toFloat()
            }
            setPadding(dp(14), dp(6), dp(14), dp(6))
            elevation = dp(6).toFloat()
        }
        val pw = PopupWindow(
            tv,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            false
        ).apply {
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
        mainHandler.postDelayed(dismiss, 240L)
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
            Color.parseColor("#3a3a3a")
        } else {
            val lum = KeyboardData.relativeLuminance(baseColor)
            if (lum > 0.35) {
                KeyboardData.blend(baseColor, Color.BLACK, 0.12f)
            } else {
                KeyboardData.blend(baseColor, Color.WHITE, 0.16f)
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
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(), normal)
        }
    }

    private fun computeKeyFontSp(): Float {
        val hDp = kbPrefs.heightDp.toFloat()
        return (hDp / 17.5f).coerceIn(16f, 23f)
    }

    // No vibration and no key sound while typing (user request).
    private fun performKeyHaptic(view: View) {
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).roundToInt()

    // =========================================================================
    // Existing Offline Voice-Typing Logic (INTACT)
    // =========================================================================

    private fun switchMode(mode: VoiceMode) {
        if (currentMode == mode) return
        if (isRecording) stopRecording()
        currentMode = mode
        modelManager.setActiveMode(mode)
        activeLangCode = if (mode == VoiceMode.FA) "fa" else modelManager.getBilingualLang()
        refreshUiState()
        preloadModelAsync()
    }

    private fun refreshUiState() {
        val status = modelManager.getStatus()
        updateMicVisual()
        waveformView?.setActive(isRecording)

        val showWarning = !isRecording && (
            !hasAudioPermission() ||
                !status.vadReady ||
                modelManager.resolveAsrModel(currentMode) == null
            )

        if (isRecording) {
            setStatusBanner(
                visible = true,
                text = voiceStatusText.ifBlank { getString(R.string.status_listening) },
                isRecordingStyle = true,
                showWaveform = true
            )
        } else if (voiceStatusIsTransient && voiceStatusText.isNotEmpty()) {
            setStatusBanner(
                visible = true,
                text = voiceStatusText,
                isRecordingStyle = voiceStatusIsError,
                showWaveform = false
            )
        } else if (showWarning) {
            val warnText = when {
                !hasAudioPermission() -> getString(R.string.status_need_mic_permission)
                !status.vadReady -> getString(R.string.status_missing_vad)
                else -> getString(R.string.status_missing_model)
            }
            setStatusBanner(
                visible = true,
                text = warnText,
                isRecordingStyle = true,
                showWaveform = false
            )
        } else {
            setStatusBanner(visible = false, text = "", isRecordingStyle = false, showWaveform = false)
        }
    }

    private fun setStatusBanner(
        visible: Boolean,
        text: String,
        isRecordingStyle: Boolean,
        showWaveform: Boolean
    ) {
        val banner = statusBanner ?: return
        banner.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) return
        val bg = if (isRecordingStyle) Color.parseColor("#f9dedc") else colors.special
        val fg = if (isRecordingStyle) Color.parseColor("#7a1a14") else KeyboardData.inkFor(colors.special)
        banner.background = GradientDrawable().apply {
            setColor(bg)
            cornerRadius = dp(12).toFloat()
        }
        statusText?.text = text
        statusText?.setTextColor(fg)
        waveformView?.visibility = if (showWaveform) View.VISIBLE else View.GONE
    }

    private fun showVoiceStatus(message: String, isError: Boolean = false, autoClearMs: Long = 0L) {
        voiceStatusText = message
        voiceStatusIsError = isError
        voiceStatusIsTransient = true
        refreshUiState()
        if (autoClearMs > 0L) {
            mainHandler.postDelayed({
                if (!isRecording && voiceStatusText == message) {
                    voiceStatusIsTransient = false
                    voiceStatusIsError = false
                    voiceStatusText = ""
                    refreshUiState()
                }
            }, autoClearMs)
        }
    }

    private fun toggleRecording() {
        if (isRecording) {
            stopRecording()
        } else {
            startRecording()
        }
    }

    private fun startRecording() {
        if (!hasAudioPermission()) {
            showVoiceStatus(getString(R.string.status_need_mic_permission), isError = true)
            openSettings()
            return
        }

        val vadFile = modelManager.getFile(ModelKind.VAD)
        if (!vadFile.exists() || vadFile.length() < 1024L) {
            showVoiceStatus(getString(R.string.status_missing_vad), isError = true)
            openSettings()
            return
        }

        val resolved = modelManager.resolveAsrModel(currentMode)
        if (resolved == null) {
            showVoiceStatus(getString(R.string.status_missing_model), isError = true)
            openSettings()
            return
        }

        val (asrFile, fallbackLang) = resolved
        val useAutoLid = (currentMode == VoiceMode.EN_FA) && modelManager.isReady(ModelKind.LID)
        val dictation = Dictation(editorGeneration, fallbackLang)
        activeDictation = dictation

        voiceStatusText = getString(R.string.status_loading)
        voiceStatusIsError = false
        voiceStatusIsTransient = false
        updateMicVisual()
        waveformView?.setActive(true)
        refreshUiState()

        asrExecutor.execute { openEngine(dictation, asrFile, vadFile, useAutoLid) }

        var startError: String? = null
        val started = audioRecorder.start(
            onChunk = { samples, count, rms ->
                mainHandler.post {
                    if (activeDictation === dictation) waveformView?.pushLevel(rms)
                }
                try {
                    asrExecutor.execute { processAudioChunk(dictation, samples, count) }
                } catch (_: RejectedExecutionException) {
                    // The service is being destroyed.
                }
            },
            onError = { msg ->
                startError = msg
                mainHandler.post {
                    if (activeDictation === dictation) {
                        stopRecording()
                        showVoiceStatus(msg, isError = true, autoClearMs = 3500L)
                    }
                }
            }
        )

        if (!started) {
            abortRecording(dictation, startError)
            asrExecutor.execute { finishEngine(dictation) }
        }
    }

    /** Main thread: give up on [dictation] and keep [message] on screen. */
    private fun abortRecording(dictation: Dictation, message: String?) {
        if (activeDictation !== dictation) return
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

    /** asrExecutor: load the models and, unless the language is still unknown, open the session. */
    private fun openEngine(dictation: Dictation, asrFile: File, vadFile: File, useAutoLid: Boolean) {
        engineDictation = null
        if (!ensureModelLoaded(asrFile, vadFile)) {
            val err = TinyAsrNative.nativeGetLastError().ifBlank { "unknown" }
            mainHandler.post {
                abortRecording(dictation, getString(R.string.status_load_error, err))
            }
            return
        }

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
        activeDictation = null
        audioRecorder.stop()
        updateMicVisual()
        waveformView?.setActive(false)
        showVoiceStatus(getString(R.string.status_finalizing))

        asrExecutor.execute { finishEngine(dictation) }
    }

    /** asrExecutor: flush buffered audio, emit the final words and close the session. */
    private fun finishEngine(dictation: Dictation) {
        if (engineDictation !== dictation) return

        if (awaitingLid && lidCount > 0) startSessionFromLidBuffer(dictation)
        awaitingLid = false

        if (sessionHandle != 0L) {
            handleEventsJson(dictation, TinyAsrNative.nativeSessionFinish(sessionHandle))
            freeSessionInternal()
        }
        engineDictation = null

        mainHandler.post {
            if (dictation.editorGeneration == editorGeneration) {
                currentInputConnection?.finishComposingText()
                hasComposingText = false
            }
            voiceStatusIsTransient = false
            voiceStatusIsError = false
            voiceStatusText = ""
            refreshUiState()
            updateSuggestions()
        }
    }

    private fun preloadModelAsync() {
        val vadFile = modelManager.getFile(ModelKind.VAD)
        val resolved = modelManager.resolveAsrModel(currentMode) ?: return
        if (!vadFile.exists()) return
        asrExecutor.execute {
            ensureModelLoaded(resolved.first, vadFile)
        }
    }

    private fun processAudioChunk(dictation: Dictation, samples: FloatArray, count: Int) {
        if (engineDictation !== dictation) return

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

    /** Decide the language only once enough SPEECH (not just audio) has been heard. */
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
            handleEventsJson(
                dictation,
                TinyAsrNative.nativeSessionPush(sessionHandle, buffered, buffered.size)
            )
        }
    }

    private fun applyGlossaryIfActive(text: String): String {
        if (text.isEmpty()) return text
        return if (glossaryStore.isEnabled()) {
            glossaryStore.apply(text)
        } else {
            text
        }
    }

    /** Main thread delivery, dropped if the user has moved to another editor. */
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
            if (sb.isNotEmpty() && !join && !t.startsWith(" ")) {
                sb.append(' ')
            }
            sb.append(t)
        }
        return sb.toString().trim()
    }

    private fun ensureModelLoaded(asrFile: File, vadFile: File): Boolean {
        if (modelHandle != 0L && loadedModelPath == asrFile.absolutePath) {
            return true
        }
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

    private fun handleBackspace() {
        val ic = currentInputConnection ?: return
        val selected = ic.getSelectedText(0)
        if (!selected.isNullOrEmpty()) {
            ic.commitText("", 1)
        } else {
            val before = ic.getTextBeforeCursor(4, 0)?.toString()
            if (!before.isNullOrEmpty()) {
                val cp = Character.codePointBefore(before, before.length)
                ic.deleteSurroundingText(Character.charCount(cp), 0)
            } else {
                ic.deleteSurroundingText(1, 0)
            }
        }
        hasComposingText = false
        updateSuggestions()
    }

    private fun handleEnter() {
        val ic = currentInputConnection ?: return
        val info = currentInputEditorInfo
        val action = (info?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        val isMultiLine = ((info?.inputType ?: 0) and EditorInfo.TYPE_TEXT_FLAG_MULTI_LINE) != 0
        if (!isMultiLine && action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) {
            ic.performEditorAction(action)
        } else {
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
        }
        hasComposingText = false
        updateSuggestions()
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
        const val LID_MIN_SPEECH = 24_000 // 1.5 s of speech at 16 kHz
        const val LID_MAX_WAIT = 64_000 // decide on less speech after 4 s of audio
        const val LID_CHECK_STEP = 8_000
        const val LID_KEEP_SILENCE = 16_000
        const val LID_BUFFER_CAPACITY = 160_000
    }
}
