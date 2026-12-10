package dev.nonlog.geminicompanion.xposed

import android.app.Activity
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import dev.nonlog.geminicompanion.model.CompanionSettings
import dev.nonlog.geminicompanion.model.ProjectIconCatalog
import dev.nonlog.geminicompanion.model.SvgPathRenderer
import dev.nonlog.geminicompanion.storage.CompanionBridge
import java.lang.ref.WeakReference
import kotlin.math.hypot

/**
 * Mounts a compact native Material 3 `@` quick-mention button beside `gemini_chat_input_plus_btn`
 * AND wires long-press on the native `+` button to trigger Preset #1 directly.
 *
 * - Uses [NativeRobinHooks.insertQuickMentions] (DexKit-resolved `InputMentionsViewModel` +
 *   coordinator `bfpa.g(InputMention, MentionAttachmentType)`) so genuine native `@` chips
 *   are inserted in < 1 ms with zero keyboard requirement and zero popup flicker.
 * - Tap `@`: opens a native Lumi bottom sheet with presets & inline editor.
 * - Long-press `@` or long-press `+`: immediately attaches Preset #1 (default: Executor + Gemini Dev).
 */
class QuickMentionOverlay(
    private val activity: Activity,
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
    private val onSettingsChanged: (CompanionSettings) -> Unit,
) {
    private var buttonRef: WeakReference<FrameLayout>? = null
    private var iconViewRef: WeakReference<ImageView>? = null
    private var lastActionBarRef: WeakReference<ViewGroup>? = null
    private val mountedBarRefs: MutableList<WeakReference<ViewGroup>> = mutableListOf()
    private var plusHostRef: WeakReference<View>? = null
    private var plusWindowCallback: PlusLongPressWindowCallback? = null
    private var drawerOpen = false
    private var lastDarkMode: Boolean? = null
    private var currentSettings: CompanionSettings = CompanionSettings()
    private var inFlight = false
    private var doneFlashRunnable: Runnable? = null

    fun setDrawerOpen(open: Boolean) {
        drawerOpen = open
        if (open) plusWindowCallback?.cancelPending()
    }

    fun isAttachedToLiveActionBar(decorView: View?): Boolean {
        val bar = findComposerActionBar(decorView) ?: return false
        val btn = findTaggedButton(bar) ?: return false
        if (!btn.isAttachedToWindow || btn.visibility != View.VISIBLE) return false
        if (buttonRef?.get() !== btn) {
            buttonRef = WeakReference(btn)
            iconViewRef = WeakReference(btn.getChildAt(0) as? ImageView)
            lastActionBarRef = WeakReference(bar)
        }
        val plus = findPlusButton(bar)
        if (plus != null && plusHostRef?.get() !== plus) {
            plusHostRef = WeakReference(plus)
        }
        if (plusWindowCallback == null && activity.window?.callback !is PlusLongPressWindowCallback) return false
        return true
    }

    fun attachOrUpdate(decorView: View?, settings: CompanionSettings) {
        currentSettings = settings
        if (!settings.enabled || !settings.quickMentionEnabled) {
            hide()
            return
        }
        val allBars = findAllComposerActionBars(decorView)
        if (allBars.isEmpty()) return
        val activeBar = selectActiveActionBar(allBars) ?: return
        val dark = isDarkTheme(activeBar)
        val themeChanged = lastDarkMode != dark

        // Mount on every composer action bar (both ZeroState / new chat and ChatHistory / existing
        // chat live simultaneously inside assistant_robin_conversation_container) so switching
        // between new and existing chats shows `@` immediately with zero flicker.
        for (bar in allBars) {
            ensureButtonMountedOnBar(bar, dark, forceTheme = themeChanged)
        }
        lastDarkMode = dark
        wirePlusButtonLongPress(activeBar)

        val activeBtn = findTaggedButton(activeBar)
        if (activeBtn != null) {
            buttonRef = WeakReference(activeBtn)
            iconViewRef = WeakReference(activeBtn.getChildAt(0) as? ImageView)
            lastActionBarRef = WeakReference(activeBar)
        }
    }

    private fun ensureButtonMountedOnBar(bar: LinearLayout, dark: Boolean, forceTheme: Boolean) {
        val existing = findTaggedButton(bar)
        if (existing != null && existing.parent === bar) {
            trackMountedBar(bar)
            if (forceTheme) {
                applyButtonTheme(existing, existing.getChildAt(0) as? ImageView, dark, done = false)
            }
            if (existing.visibility != View.VISIBLE) {
                existing.visibility = View.VISIBLE
            }
            return
        }
        val btn = createQuickMentionButton(dark)
        val insertIndex = computeInsertIndex(bar)
        // Trimmed to 32dp width so the `@` icon sits snugly next to `+` without crowding Ask Gemini
        val lp = LinearLayout.LayoutParams(dp(32f), dp(48f)).apply {
            gravity = Gravity.CENTER_VERTICAL
            marginEnd = 0
        }
        val focusedEdit = activity.currentFocus as? EditText
        val savedSelStart = focusedEdit?.selectionStart ?: -1
        val savedSelEnd = focusedEdit?.selectionEnd ?: -1
        runCatching {
            bar.addView(btn, insertIndex.coerceIn(0, bar.childCount), lp)
            trackMountedBar(bar)
            if (focusedEdit != null && focusedEdit.isAttachedToWindow) {
                focusedEdit.isCursorVisible = true
                focusedEdit.post {
                    runCatching {
                        if (focusedEdit.isAttachedToWindow && focusedEdit.isShown) {
                            focusedEdit.isCursorVisible = true
                            if (!focusedEdit.hasFocus()) focusedEdit.requestFocus()
                            val len = focusedEdit.text?.length ?: 0
                            if (focusedEdit.selectionStart < 0 && savedSelStart >= 0) {
                                val start = savedSelStart.coerceIn(0, len)
                                val end = savedSelEnd.coerceIn(start, len)
                                focusedEdit.setSelection(start, end)
                            }
                        }
                    }
                }
            }
        }.onFailure { t ->
            Log.w(TAG, "Failed to mount QuickMention button: ${t.message}")
        }
    }

    private fun trackMountedBar(bar: ViewGroup) {
        val it = mountedBarRefs.iterator()
        while (it.hasNext()) {
            val existing = it.next().get()
            if (existing == null) it.remove()
            else if (existing === bar) return
        }
        mountedBarRefs.add(WeakReference(bar))
    }

    fun hide() {
        doneFlashRunnable?.let { mainHandler.removeCallbacks(it) }
        doneFlashRunnable = null
        plusWindowCallback?.let { cb ->
            cb.cancelPending()
            val win = activity.window
            if (win?.callback === cb) { runCatching { win.callback = cb.delegate } }
        }
        plusWindowCallback = null
        plusHostRef = null
        val btn = buttonRef?.get()
        if (btn != null) {
            (btn.parent as? ViewGroup)?.let { p -> runCatching { p.removeView(btn) } }
        }
        lastActionBarRef?.get()?.let { bar ->
            findTaggedButton(bar)?.let { stale -> runCatching { bar.removeView(stale) } }
        }
        for (ref in mountedBarRefs) {
            ref.get()?.let { bar ->
                findTaggedButton(bar)?.let { stale -> runCatching { bar.removeView(stale) } }
            }
        }
        mountedBarRefs.clear()
        buttonRef = null
        iconViewRef = null
        lastActionBarRef = null
        lastDarkMode = null
    }

    private fun isVisiblyOnScreen(view: View?): Boolean {
        if (view == null || !view.isAttachedToWindow || !view.isShown) return false
        if (view.width <= 0 || view.height <= 0 || view.alpha <= 0.05f) return false
        val r = Rect()
        return view.getGlobalVisibleRect(r) && r.width() > 0 && r.height() > 0
    }

    private fun findAllComposerActionBars(decorView: View?): List<LinearLayout> {
        if (decorView == null) return emptyList()
        val out = ArrayList<LinearLayout>(2)
        val queue = ArrayDeque<View>()
        queue.add(decorView)
        while (queue.isNotEmpty()) {
            val v = queue.removeFirst()
            if (v is LinearLayout && v.isAttachedToWindow) {
                val entryName = if (v.id != View.NO_ID) {
                    runCatching { v.resources.getResourceEntryName(v.id) }.getOrNull()
                } else {
                    null
                }
                val isKnownBar = entryName == "assistant_robin_input_collapsed_action_bar" ||
                    entryName == "assistant_robin_input_expanded_action_bar" ||
                    (v.visibility == View.VISIBLE && v.orientation == LinearLayout.HORIZONTAL && findPlusButton(v) != null)
                if (isKnownBar) {
                    out.add(v)
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) queue.add(v.getChildAt(i))
            }
        }
        return out
    }

    private fun selectActiveActionBar(bars: List<LinearLayout>): LinearLayout? {
        if (bars.isEmpty()) return null
        // Prefer a bar whose `+` button and bar itself are actually visible on screen.
        val onScreenWithPlus = bars.filter { bar ->
            isVisiblyOnScreen(bar) && isVisiblyOnScreen(findPlusButton(bar))
        }
        if (onScreenWithPlus.isNotEmpty()) return onScreenWithPlus.last()
        val onScreen = bars.filter { isVisiblyOnScreen(it) }
        if (onScreen.isNotEmpty()) return onScreen.last()
        val shown = bars.filter { it.isShown }
        if (shown.isNotEmpty()) return shown.last()
        return bars.last()
    }

    private fun findComposerActionBar(decorView: View?): LinearLayout? {
        return selectActiveActionBar(findAllComposerActionBars(decorView))
    }

    private fun findComposerEditText(decorView: View?): EditText? {
        if (decorView == null) return null
        // First check inside the active visible composer bar and its immediate input half-sheet
        // ancestor so we NEVER pick the hidden ZeroState EditText while inside an existing chat.
        val activeBar = findComposerActionBar(decorView)
        if (activeBar != null) {
            var scope: View? = activeBar
            for (up in 0..3) {
                val found = findBestEditTextUnder(scope)
                if (found != null) return found
                val parent = scope?.parent as? View ?: break
                val parentName = if (parent.id != View.NO_ID) {
                    runCatching { parent.resources.getResourceEntryName(parent.id) }.getOrNull()
                } else {
                    null
                }
                scope = parent
                if (parentName == "assistant_robin_chat_input_container") break
            }
        }
        return findBestEditTextUnder(decorView)
    }

    private fun findBestEditTextUnder(root: View?): EditText? {
        if (root == null) return null
        val all = ArrayList<EditText>(2)
        val queue = ArrayDeque<View>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val v = queue.removeFirst()
            if (v is EditText && v.isAttachedToWindow && v.isEnabled) {
                all.add(v)
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) queue.add(v.getChildAt(i))
            }
        }
        if (all.isEmpty()) return null
        val named = all.filter { ed ->
            ed.id != View.NO_ID && runCatching { ed.resources.getResourceEntryName(ed.id) }.getOrNull() ==
                "assistant_robin_input_collapsed_text_half_sheet"
        }
        named.lastOrNull { isVisiblyOnScreen(it) }?.let { return it }
        all.lastOrNull { isVisiblyOnScreen(it) }?.let { return it }
        named.lastOrNull { it.isShown }?.let { return it }
        all.lastOrNull { it.isShown }?.let { return it }
        return named.lastOrNull() ?: all.lastOrNull()
    }

    private fun findTaggedButton(bar: ViewGroup): FrameLayout? {
        for (i in 0 until bar.childCount) {
            val child = bar.getChildAt(i)
            if (child is FrameLayout && child.tag == BUTTON_TAG) return child
        }
        return null
    }

    private fun findPlusButton(bar: ViewGroup): View? {
        val plusId = bar.resources.getIdentifier("gemini_chat_input_plus_btn", "id", bar.context.packageName)
        for (i in 0 until bar.childCount) {
            val child = bar.getChildAt(i)
            if (plusId != 0 && child.id == plusId) return child
            if (child.id != View.NO_ID) {
                val entry = runCatching { bar.resources.getResourceEntryName(child.id) }.getOrNull()
                if (entry == "gemini_chat_input_plus_btn") return child
            }
        }
        return null
    }

    private fun computeInsertIndex(bar: ViewGroup): Int {
        val plus = findPlusButton(bar)
        if (plus != null) {
            val idx = bar.indexOfChild(plus)
            if (idx >= 0) return idx + 1
        }
        return if (bar.childCount > 0) 1 else 0
    }

    /**
     * Wires long-press on the native Compose `+` button (`gemini_chat_input_plus_btn`) to trigger
     * Preset #1 immediately, while keeping normal short-tap `+` 100% intact.
     */
    private fun wirePlusButtonLongPress(bar: ViewGroup) {
        val plusHost = findPlusButton(bar) ?: return
        plusHostRef = WeakReference(plusHost)
        val window = activity.window ?: return
        val currentCb = window.callback ?: return
        if (currentCb is PlusLongPressWindowCallback) {
            plusWindowCallback = currentCb
            return
        }
        if (plusWindowCallback != null && currentCb !== plusWindowCallback?.delegate) {
            // Another transient wrapper (e.g. floating paste ActionMode) wrapped our callback;
            // do not re-wrap window.callback mid-gesture/mid-paste.
            return
        }
        val wrapped = PlusLongPressWindowCallback(currentCb)
        window.callback = wrapped
        plusWindowCallback = wrapped
        Log.i(TAG, "Installed Window.Callback plus long-press interceptor (plus=${plusHost.javaClass.simpleName})")
    }

    private inner class PlusLongPressWindowCallback(
        val delegate: Window.Callback,
    ) : Window.Callback by delegate {
        private val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop.toFloat()
        private val loc = IntArray(2)
        private var trackingPlus = false
        private var longPressFired = false
        private var injectingCancel = false
        private var downX = 0f
        private var downY = 0f
        private var downTimeMs = 0L
        private var pendingLongPress: Runnable? = null

        fun cancelPending() {
            pendingLongPress?.let { mainHandler.removeCallbacks(it) }
            pendingLongPress = null
            trackingPlus = false
            longPressFired = false
        }

        private fun cancelTimerOnly() {
            pendingLongPress?.let { mainHandler.removeCallbacks(it) }
            pendingLongPress = null
        }

        private fun resolveLivePlusHost(): View? {
            val cached = plusHostRef?.get()
            if (isVisiblyOnScreen(cached)) return cached
            val bar = findComposerActionBar(activity.window?.decorView) ?: return null
            val fresh = findPlusButton(bar) ?: return null
            plusHostRef = WeakReference(fresh)
            return fresh.takeIf { isVisiblyOnScreen(it) || (it.isAttachedToWindow && it.isShown) }
        }

        override fun dispatchTouchEvent(event: MotionEvent?): Boolean {
            if (event == null || injectingCancel || !currentSettings.enabled || !currentSettings.quickMentionEnabled) {
                return delegate.dispatchTouchEvent(event)
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelPending()
                    if (!drawerOpen) {
                        val plus = resolveLivePlusHost()
                        if (plus != null && plus.width > 0 && plus.height > 0) {
                            plus.getLocationInWindow(loc)
                            val x = event.x
                            val y = event.y
                            val hit = x >= loc[0] && x <= loc[0] + plus.width &&
                                y >= loc[1] && y <= loc[1] + plus.height
                            if (hit) {
                                trackingPlus = true
                                downX = x
                                downY = y
                                downTimeMs = event.downTime
                                val task = Runnable {
                                    pendingLongPress = null
                                    if (!trackingPlus || drawerOpen || !currentSettings.enabled || !currentSettings.quickMentionEnabled) {
                                        return@Runnable
                                    }
                                    longPressFired = true
                                    runCatching { plus.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) }
                                    val cancelEv = MotionEvent.obtain(
                                        downTimeMs, SystemClock.uptimeMillis(),
                                        MotionEvent.ACTION_CANCEL, downX, downY, 0,
                                    )
                                    injectingCancel = true
                                    runCatching { delegate.dispatchTouchEvent(cancelEv) }
                                    injectingCancel = false
                                    cancelEv.recycle()
                                    if (!inFlight) {
                                        val primary = currentSettings.normalizedQuickMentionPresets.firstOrNull()
                                        if (primary != null) {
                                            Log.i(TAG, "Plus button long-press -> inserting preset ${primary.label}")
                                            insertPresetTools(primary.tools)
                                        }
                                    }
                                }
                                pendingLongPress = task
                                mainHandler.postDelayed(task, PLUS_LONG_PRESS_MS)
                            }
                        }
                    }
                    return delegate.dispatchTouchEvent(event)
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (trackingPlus) { cancelTimerOnly(); trackingPlus = false }
                    return delegate.dispatchTouchEvent(event)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (trackingPlus) {
                        if (longPressFired) return true
                        if (pendingLongPress != null && hypot(event.x - downX, event.y - downY) > touchSlop) {
                            cancelTimerOnly()
                            trackingPlus = false
                        }
                    }
                    return delegate.dispatchTouchEvent(event)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    cancelTimerOnly()
                    val swallow = trackingPlus && longPressFired
                    trackingPlus = false
                    longPressFired = false
                    if (swallow) return true
                    return delegate.dispatchTouchEvent(event)
                }
            }
            return delegate.dispatchTouchEvent(event)
        }
    }

    private fun createQuickMentionButton(dark: Boolean): FrameLayout {
        val iconIv = ImageView(activity).apply {
            setImageDrawable(AtSymbolDrawable(dp(19f)))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        iconViewRef = WeakReference(iconIv)

        val container = FrameLayout(activity).apply {
            tag = BUTTON_TAG
            contentDescription = "Quick @ tools"
            isClickable = true
            isLongClickable = true
            isFocusable = false
            isFocusableInTouchMode = false
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            val circleSize = dp(32f)
            addView(
                iconIv,
                FrameLayout.LayoutParams(circleSize, circleSize, Gravity.CENTER),
            )
            setOnClickListener {
                if (inFlight) return@setOnClickListener
                showPresetPickerSheet()
            }
            setOnLongClickListener {
                if (inFlight) return@setOnLongClickListener true
                runCatching { performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) }
                val primary = currentSettings.normalizedQuickMentionPresets.firstOrNull()
                if (primary != null) {
                    insertPresetTools(primary.tools)
                }
                true
            }
        }
        applyButtonTheme(container, iconIv, dark, done = false)
        return container
    }

    private fun applyButtonTheme(
        container: FrameLayout?,
        iconIv: ImageView?,
        dark: Boolean,
        done: Boolean,
        busy: Boolean = false,
    ) {
        if (container == null || iconIv == null) return
        val iconColor = when {
            done -> if (dark) Color.parseColor("#81C995") else Color.parseColor("#188038")
            busy -> if (dark) Color.parseColor("#A8C7FA") else Color.parseColor("#0B57D0")
            dark -> Color.parseColor("#E3E3E3")
            else -> Color.parseColor("#444746")
        }
        val bgColor = when {
            done -> if (dark) Color.parseColor("#2881C995") else Color.parseColor("#1F188038")
            else -> Color.TRANSPARENT
        }
        val rippleColor = if (dark) Color.parseColor("#24F2F2F2") else Color.parseColor("#1A1F1F1F")
        val bgDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(bgColor)
        }
        val maskDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
        }
        iconIv.background = RippleDrawable(ColorStateList.valueOf(rippleColor), bgDrawable, maskDrawable)
        (iconIv.drawable as? AtSymbolDrawable)?.setTint(iconColor)
        container.alpha = if (busy) 0.65f else 1f
    }

    private fun showPresetPickerSheet() {
        NativeRobinHooks.warmUpMentionsIfNeeded()
        val presets = currentSettings.normalizedQuickMentionPresets
        val editText = findComposerEditText(activity.window?.decorView)
        val nativeAttached = NativeRobinHooks.getAttachedMentionNames(editText)
        val existingText = editText?.text
        val extPaths = ProjectIconCatalog.specFor("extension", 12).paths

        GeminiSheetHelper.showBottomSheet(
            activity = activity,
            title = "Quick @ tools",
            subtitle = "Tap to attach · Long-press @ or + for #1",
            edgeToEdgeList = true,
        ) { sheet, body, p ->
            presets.forEachIndexed { idx, preset ->
                val allAttached = if (nativeAttached.isNotEmpty()) {
                    preset.tools.isNotEmpty() && preset.tools.all {
                        CompanionSettings.normalizeMentionName(it) in nativeAttached
                    }
                } else {
                    CompanionSettings.filterPendingMentionTools(preset.tools, existingText).first.isEmpty()
                }
                val trailing = when {
                    allAttached -> "✓"
                    idx == 0 -> "Default"
                    else -> null
                }
                val icon = SvgPathRenderer.createDrawable(activity, extPaths, 22f)
                body.addView(
                    GeminiSheetHelper.makeSheetListRow(
                        activity = activity,
                        label = preset.label,
                        p = p,
                        icon = icon,
                        trailing = trailing,
                        highlighted = idx == 0 && !allAttached,
                    ) {
                        sheet.dismiss()
                        mainHandler.postDelayed({ insertPresetTools(preset.tools) }, 60L)
                    }
                )
            }

            body.addView(View(activity).apply {
                setBackgroundColor(p.outlineSubtle)
                alpha = 0.45f
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(1f),
                ).apply {
                    topMargin = dp(6f)
                    bottomMargin = dp(6f)
                    marginStart = dp(24f)
                    marginEnd = dp(24f)
                }
            })

            body.addView(
                GeminiSheetHelper.makeSheetListRow(
                    activity = activity,
                    label = "Customize presets…",
                    p = p,
                    icon = AtSymbolDrawable(dp(22f)),
                ) {
                    sheet.dismiss()
                    mainHandler.postDelayed({ showEditPresetsSheet() }, 160L)
                }
            )
        }
    }

    private fun showEditPresetsSheet() {
        val initialText = CompanionSettings.formatQuickMentionPresetsText(
            currentSettings.normalizedQuickMentionPresets,
        )
        GeminiSheetHelper.showBottomSheet(
            activity = activity,
            title = "Quick @ tool presets",
            subtitle = "One per line: Label: Tool 1, Tool 2 (line 1 = long-press default)",
        ) { sheet, body, p ->
            val input = GeminiSheetHelper.makeOutlinedInput(
                activity = activity,
                hintText = "Executor + Gemini Dev: Executor, Gemini Dev",
                initialValue = initialText,
                p = p,
                inputTypeFlags = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            ).apply {
                setSingleLine(false)
                minLines = 4
                maxLines = 8
                gravity = Gravity.TOP or Gravity.START
            }
            body.addView(input)

            val btnRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(4f) }
            }

            btnRow.addView(
                GeminiSheetHelper.makePillButton(activity, "Reset", p) {
                    input.setText(
                        CompanionSettings.formatQuickMentionPresetsText(
                            CompanionSettings.defaultQuickMentionPresets(),
                        )
                    )
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = dp(8f) }
                }
            )

            btnRow.addView(
                GeminiSheetHelper.makePillButton(activity, "Cancel", p) {
                    sheet.dismiss()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = dp(8f) }
                }
            )

            btnRow.addView(
                GeminiSheetHelper.makePillButton(activity, "Save", p, primary = true) {
                    val parsed = CompanionSettings.parseQuickMentionPresetsText(input.text?.toString())
                    val updated = currentSettings.copy(quickMentionPresets = parsed)
                    currentSettings = updated
                    CompanionBridge.saveSettings(activity, updated)
                    onSettingsChanged(updated)
                    sheet.dismiss()
                    Toast.makeText(activity, "Saved ${parsed.size} quick @ presets", Toast.LENGTH_SHORT).show()
                }
            )
            body.addView(btnRow)
        }
    }

    fun insertPresetTools(tools: List<String>) {
        if (inFlight) return
        val decor = activity.window?.decorView ?: return
        val editText = findComposerEditText(decor)
        if (editText == null) {
            Toast.makeText(activity, "Chat input not ready", Toast.LENGTH_SHORT).show()
            return
        }

        inFlight = true
        setVisualState(busy = true, done = false)

        NativeRobinHooks.insertQuickMentions(tools, editText) { res ->
            inFlight = false
            if (res.missing.isEmpty() && (res.inserted.isNotEmpty() || res.skipped.isNotEmpty())) {
                flashDone()
            } else {
                setVisualState(busy = false, done = false)
            }
            if (res.error != null) {
                Log.w(TAG, "QuickMention native error=${res.error} missing=${res.missing}")
                Toast.makeText(
                    activity,
                    "Quick @ unavailable (${res.error})",
                    Toast.LENGTH_SHORT,
                ).show()
            } else if (res.missing.isNotEmpty()) {
                val msg = if (res.availableCount == 0) {
                    "Connectors still loading — tap again"
                } else {
                    "Mention not found: ${res.missing.joinToString(", ")}"
                }
                Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun setVisualState(busy: Boolean, done: Boolean) {
        val container = buttonRef?.get() ?: return
        val dark = isDarkTheme(container)
        applyButtonTheme(container, iconViewRef?.get(), dark, done = done, busy = busy)
    }

    private fun flashDone() {
        doneFlashRunnable?.let { mainHandler.removeCallbacks(it) }
        setVisualState(busy = false, done = true)
        val r = Runnable { setVisualState(busy = false, done = false) }
        doneFlashRunnable = r
        mainHandler.postDelayed(r, 700L)
    }

    private fun isDarkTheme(view: View? = null): Boolean {
        val ctx = view?.context ?: activity
        return (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    private fun dp(v: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        v,
        activity.resources.displayMetrics,
    ).toInt()

    private class AtSymbolDrawable(
        private val intrinsicPx: Int,
    ) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.WHITE
        }
        private val outerArc = RectF()
        private val tailArc = RectF()
        private val path = Path()

        override fun getIntrinsicWidth(): Int = intrinsicPx
        override fun getIntrinsicHeight(): Int = intrinsicPx

        override fun draw(canvas: Canvas) {
            val b = bounds
            val side = minOf(b.width(), b.height()).toFloat()
            if (side <= 0f) return
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            val scale = side / 24f
            paint.strokeWidth = (1.9f * scale).coerceAtLeast(1.5f)

            canvas.drawCircle(cx, cy, 4f * scale, paint)

            val rOuter = 9.2f * scale
            outerArc.set(cx - rOuter, cy - rOuter, cx + rOuter, cy + rOuter)
            path.reset()
            val innerRightX = cx + 4f * scale
            val outerRightX = cx + rOuter
            path.moveTo(innerRightX, cy - 4f * scale)
            path.lineTo(innerRightX, cy + 1.2f * scale)
            tailArc.set(innerRightX, cy - 1.4f * scale, outerRightX, cy + 3.8f * scale)
            path.arcTo(tailArc, 180f, -180f, false)
            path.lineTo(outerRightX, cy)
            path.arcTo(outerArc, 0f, -308f, false)
            canvas.drawPath(path, paint)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha.coerceIn(0, 255)
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
            invalidateSelf()
        }

        override fun setTint(tintColor: Int) {
            paint.color = tintColor
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    companion object {
        private const val TAG = "GeminiCompanion"
        private const val BUTTON_TAG = "gxu_quick_mention_btn"
        private const val PLUS_LONG_PRESS_MS = 420L
    }
}
