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
import android.text.Spanned
import android.text.style.ReplacementSpan
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import dev.nonlog.geminicompanion.model.CompanionSettings
import dev.nonlog.geminicompanion.model.ProjectIconCatalog
import dev.nonlog.geminicompanion.model.QuickMentionPreset
import dev.nonlog.geminicompanion.model.SvgPathRenderer
import dev.nonlog.geminicompanion.storage.CompanionBridge
import java.lang.ref.WeakReference
import java.util.Locale

/**
 * Injects a native Material 3 `@` quick-mention button into Gemini Android's chat composer bar
 * (`assistant_robin_input_collapsed_action_bar`, immediately beside `gemini_chat_input_plus_btn`).
 *
 * - Pure Android View mount (`isFocusable = false`, `isFocusableInTouchMode = false`) with ZERO
 *   passive `AccessibilityNodeProvider` polling, so Gboard & Compose text focus stay untouched.
 * - Tap: opens a native Lumi bottom sheet listing presets (default: Dual `Executor + Gemini Dev`,
 *   `Executor`, `Gemini Dev`) plus inline preset editor.
 * - Long-press: inserts Preset #1 immediately (default: Dual `Executor + Gemini Dev`).
 * - Inserts ASCII `@` directly via `EditText.editableText.insert(...)`, bypassing Chinese IME
 *   full-width `＠` conversion, then matches & clicks the native suggestion item across windows.
 */
class QuickMentionOverlay(
    private val activity: Activity,
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
    private val onSettingsChanged: (CompanionSettings) -> Unit,
) {
    private var buttonRef: WeakReference<FrameLayout>? = null
    private var iconViewRef: WeakReference<ImageView>? = null
    private var lastActionBarRef: WeakReference<ViewGroup>? = null
    private var lastDarkMode: Boolean? = null
    private var currentSettings: CompanionSettings = CompanionSettings()
    private var inFlight = false
    private var doneFlashRunnable: Runnable? = null

    fun isAttachedToLiveActionBar(decorView: View?): Boolean {
        val btn = buttonRef?.get() ?: return false
        if (!btn.isAttachedToWindow || btn.visibility != View.VISIBLE) return false
        val bar = findComposerActionBar(decorView) ?: return false
        return btn.parent === bar
    }

    fun attachOrUpdate(decorView: View?, settings: CompanionSettings) {
        currentSettings = settings
        if (!settings.enabled || !settings.quickMentionEnabled) {
            hide()
            return
        }
        val bar = findComposerActionBar(decorView) ?: return
        val dark = isDarkTheme(bar)
        val existing = findTaggedButton(bar) ?: buttonRef?.get()

        if (existing != null && existing.parent === bar) {
            buttonRef = WeakReference(existing)
            lastActionBarRef = WeakReference(bar)
            if (lastDarkMode != dark) {
                lastDarkMode = dark
                applyButtonTheme(existing, iconViewRef?.get(), dark, done = false)
            }
            if (existing.visibility != View.VISIBLE) {
                existing.visibility = View.VISIBLE
            }
            return
        }

        // Remove stale instance from any previous action bar before mounting into the new one
        existing?.let { old ->
            (old.parent as? ViewGroup)?.let { p ->
                runCatching { p.removeView(old) }
            }
        }

        val btn = createQuickMentionButton(dark)
        val insertIndex = computeInsertIndex(bar)
        val lp = LinearLayout.LayoutParams(dp(36f), dp(48f)).apply {
            gravity = Gravity.CENTER_VERTICAL
            marginEnd = dp(2f)
        }
        runCatching {
            bar.addView(btn, insertIndex.coerceIn(0, bar.childCount), lp)
            buttonRef = WeakReference(btn)
            lastActionBarRef = WeakReference(bar)
            lastDarkMode = dark
        }.onFailure { t ->
            Log.w(TAG, "Failed to mount QuickMention button: ${t.message}")
        }
    }

    fun hide() {
        doneFlashRunnable?.let { mainHandler.removeCallbacks(it) }
        doneFlashRunnable = null
        val btn = buttonRef?.get()
        if (btn != null) {
            (btn.parent as? ViewGroup)?.let { p ->
                runCatching { p.removeView(btn) }
            }
        }
        lastActionBarRef?.get()?.let { bar ->
            findTaggedButton(bar)?.let { stale ->
                runCatching { bar.removeView(stale) }
            }
        }
        buttonRef = null
        iconViewRef = null
        lastActionBarRef = null
        lastDarkMode = null
    }

    private fun findComposerActionBar(decorView: View?): LinearLayout? {
        if (decorView == null) return null
        val direct = UiNodeInspector.findViewByResourceName(
            decorView,
            "assistant_robin_input_collapsed_action_bar",
        ) as? LinearLayout
        if (direct != null && direct.isAttachedToWindow && direct.visibility == View.VISIBLE) {
            return direct
        }
        return null
    }

    private fun findComposerEditText(decorView: View?): EditText? {
        if (decorView == null) return null
        val direct = UiNodeInspector.findViewByResourceName(
            decorView,
            "assistant_robin_input_collapsed_text_half_sheet",
        ) as? EditText
        if (direct != null && direct.isAttachedToWindow) return direct

        val container = UiNodeInspector.findViewByResourceName(
            decorView,
            "assistant_robin_chat_input_half_sheet",
        ) ?: UiNodeInspector.findViewByResourceName(
            decorView,
            "assistant_robin_chat_input_container",
        ) ?: decorView

        val queue = ArrayDeque<View>()
        queue.add(container)
        while (queue.isNotEmpty()) {
            val v = queue.removeFirst()
            if (v is EditText && v.isShown && v.isEnabled) return v
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) queue.add(v.getChildAt(i))
            }
        }
        return null
    }

    private fun findTaggedButton(bar: ViewGroup): FrameLayout? {
        for (i in 0 until bar.childCount) {
            val child = bar.getChildAt(i)
            if (child is FrameLayout && child.tag == BUTTON_TAG) return child
        }
        return null
    }

    private fun computeInsertIndex(bar: ViewGroup): Int {
        val plusId = bar.resources.getIdentifier("gemini_chat_input_plus_btn", "id", bar.context.packageName)
        if (plusId != 0) {
            for (i in 0 until bar.childCount) {
                if (bar.getChildAt(i).id == plusId) return i + 1
            }
        }
        return if (bar.childCount > 0) 1 else 0
    }

    private fun createQuickMentionButton(dark: Boolean): FrameLayout {
        val iconIv = ImageView(activity).apply {
            setImageDrawable(AtSymbolDrawable(dp(20f)))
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
            val circleSize = dp(34f)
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
        val presets = currentSettings.normalizedQuickMentionPresets
        val existingText = findComposerEditText(activity.window?.decorView)?.text
        val extPaths = ProjectIconCatalog.specFor("extension", 12).paths

        GeminiSheetHelper.showBottomSheet(
            activity = activity,
            title = "Quick @ tools",
            subtitle = "Tap to attach · Long-press @ for #1",
            edgeToEdgeList = true,
        ) { sheet, body, p ->
            presets.forEachIndexed { idx, preset ->
                val (pending, _) = CompanionSettings.filterPendingMentionTools(preset.tools, existingText)
                val allAttached = pending.isEmpty()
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
                        mainHandler.postDelayed({ insertPresetTools(preset.tools) }, 200L)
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
                    mainHandler.postDelayed({ showEditPresetsSheet() }, 180L)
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

        val (pending, skipped) = CompanionSettings.filterPendingMentionTools(tools, editText.text)
        if (pending.isEmpty()) {
            focusAndPlaceCaretAtEnd(editText)
            flashDone()
            if (skipped.isNotEmpty()) {
                Log.i(TAG, "QuickMention skipped already attached: $skipped")
            }
            return
        }

        inFlight = true
        setVisualState(busy = true, done = false)

        val inserted = ArrayList<String>()
        val missing = ArrayList<String>()

        fun finishAll() {
            inFlight = false
            focusAndPlaceCaretAtEnd(editText)
            if (inserted.isNotEmpty() && missing.isEmpty()) {
                flashDone()
            } else {
                setVisualState(busy = false, done = false)
            }
            if (missing.isNotEmpty()) {
                Toast.makeText(
                    activity,
                    "Mention not found: ${missing.joinToString(", ")}",
                    Toast.LENGTH_SHORT,
                ).show()
            }
            Log.i(TAG, "QuickMention complete: inserted=$inserted skipped=$skipped missing=$missing")
        }

        fun runNext(index: Int) {
            if (activity.isFinishing || activity.isDestroyed) {
                inFlight = false
                return
            }
            if (index >= pending.size) {
                finishAll()
                return
            }
            val toolName = pending[index]
            insertSingleMention(editText, toolName) { ok ->
                if (ok) inserted.add(toolName) else missing.add(toolName)
                mainHandler.postDelayed({ runNext(index + 1) }, 200L)
            }
        }

        if (!editText.hasFocus()) {
            runCatching { editText.requestFocus() }
            mainHandler.postDelayed({ runNext(0) }, 120L)
        } else {
            runNext(0)
        }
    }

    private fun insertSingleMention(
        editText: EditText,
        toolName: String,
        onComplete: (Boolean) -> Unit,
    ) {
        val editable = editText.text
        if (editable == null) {
            onComplete(false)
            return
        }

        val insertPos = computeMentionInsertOffset(editable)
        val needsSpaceAfter = insertPos < editable.length && !editable[insertPos].isWhitespace()
        val needsSpaceBefore = insertPos > 0 && !editable[insertPos - 1].isWhitespace()

        var atStart = insertPos
        runCatching {
            if (needsSpaceBefore) {
                editable.insert(atStart, " ")
                atStart += 1
            }
            if (needsSpaceAfter) {
                editable.insert(atStart, " ")
            }
            editable.insert(atStart, "@")
            editText.setSelection((atStart + 1).coerceAtMost(editable.length))
        }.onFailure { t ->
            Log.w(TAG, "QuickMention insert '@' failed: ${t.message}")
            onComplete(false)
            return
        }

        var typedQuery = false
        var injectedLen = 1
        var attempt = 0
        val maxAttempts = 14

        fun cleanupInjectedText() {
            runCatching {
                val cur = editText.text ?: return
                val end = (atStart + injectedLen).coerceAtMost(cur.length)
                if (atStart in 0 until end) {
                    val slice = cur.subSequence(atStart, end).toString()
                    if (slice.startsWith("@")) {
                        cur.delete(atStart, end)
                    }
                }
            }
        }

        fun pollStep() {
            if (activity.isFinishing || activity.isDestroyed) {
                onComplete(false)
                return
            }
            val hit = findMentionSuggestionNode(editText, toolName)
            if (hit != null) {
                val clicked = triggerNodeClick(hit)
                Log.i(TAG, "QuickMention clicked '$toolName': ok=$clicked label='${hit.label}'")
                if (clicked) {
                    onComplete(true)
                } else {
                    cleanupInjectedText()
                    onComplete(false)
                }
                return
            }

            attempt++
            // After 3 quick checks (~260ms), type the connector name to filter long suggestion lists
            if (!typedQuery && attempt == 3) {
                typedQuery = true
                runCatching {
                    val cur = editText.text
                    val afterAt = (atStart + 1).coerceAtMost(cur.length)
                    if (atStart < cur.length && cur[atStart] == '@') {
                        cur.insert(afterAt, toolName)
                        injectedLen = 1 + toolName.length
                        editText.setSelection((afterAt + toolName.length).coerceAtMost(cur.length))
                    }
                }
            }

            if (attempt >= maxAttempts) {
                cleanupInjectedText()
                onComplete(false)
                return
            }
            mainHandler.postDelayed({ pollStep() }, 95L)
        }

        mainHandler.postDelayed({ pollStep() }, 110L)
    }

    private fun computeMentionInsertOffset(editable: CharSequence): Int {
        val len = editable.length
        if (len == 0) return 0
        var offset = 0

        if (editable is Spanned) {
            val spans = editable.getSpans(0, len, ReplacementSpan::class.java)
            var progressed = true
            while (progressed && offset < len) {
                progressed = false
                for (sp in spans) {
                    val s = editable.getSpanStart(sp)
                    val e = editable.getSpanEnd(sp)
                    if (s == offset && e > offset) {
                        offset = e
                        while (offset < len && editable[offset].isWhitespace()) offset++
                        progressed = true
                        break
                    }
                }
            }
        }

        // Also skip leading plain `@Word ` mention tokens if any
        val str = editable.toString()
        while (offset < len && str[offset] == '@') {
            val nextSpace = str.indexOf(' ', offset)
            if (nextSpace < 0) {
                offset = len
                break
            }
            offset = nextSpace + 1
            while (offset < len && str[offset].isWhitespace()) offset++
        }
        return offset.coerceIn(0, len)
    }

    private fun findMentionSuggestionNode(editText: EditText, toolName: String): UiNodeSnapshot? {
        val target = CompanionSettings.normalizeMentionName(toolName)
        if (target.isEmpty()) return null

        val editRect = Rect()
        editText.getGlobalVisibleRect(editRect)
        val decor = activity.window?.decorView
        val historyView = UiNodeInspector.findViewByResourceName(decor, "assistant_robin_chat_history_list")
        val headerView = UiNodeInspector.findViewByResourceName(decor, "assistant_robin_chat_header_container")
        val drawerView = UiNodeInspector.findViewByResourceName(decor, "assistant_robin_side_nav_host_drawer_container")
        val ownBtn = buttonRef?.get()

        // Inspect popup/overlay windows on top FIRST, then activity decorView
        val roots = UiNodeInspector.getAllRootViews()
        val orderedRoots = ArrayList<View>(roots.size + 1)
        for (i in roots.indices.reversed()) {
            val r = roots[i]
            if (r !== decor && r.visibility == View.VISIBLE) orderedRoots.add(r)
        }
        if (decor != null) orderedRoots.add(decor)

        var bestPartial: UiNodeSnapshot? = null

        for (root in orderedRoots) {
            val nodes = UiNodeInspector.collectNodes(root, maxNodes = 260)
            for (n in nodes) {
                val vr = n.viewRef
                if (vr === editText || vr === ownBtn) continue
                if (isDescendantOf(vr, historyView) || isDescendantOf(vr, headerView) || isDescendantOf(vr, drawerView)) {
                    continue
                }
                // Skip text echoed inside the composer input itself
                if (!editRect.isEmpty && editRect.contains(n.bounds)) continue

                val isActionable = n.clickable || n.clickableVirtualId != null || hasClickableAncestor(vr)
                if (!isActionable) continue

                val matchRank = matchToolCandidate(n, target)
                if (matchRank == 2) return n
                if (matchRank == 1 && bestPartial == null) bestPartial = n
            }
        }
        return bestPartial
    }

    private fun matchToolCandidate(node: UiNodeSnapshot, targetNorm: String): Int {
        val rawCandidates = listOf(node.text, node.contentDesc)
        for (raw in rawCandidates) {
            if (raw.isBlank()) continue
            val firstLine = raw.lineSequence().firstOrNull()?.trim().orEmpty()
            val commaHead = firstLine.substringBefore(',').trim()
            val normFull = CompanionSettings.normalizeMentionName(raw)
            val normLine = CompanionSettings.normalizeMentionName(firstLine)
            val normHead = CompanionSettings.normalizeMentionName(commaHead)

            if (normLine == "connectors" || normLine == "skills" || normLine.startsWith("view all")) {
                continue
            }
            if (normFull == targetNorm || normLine == targetNorm || normHead == targetNorm) {
                return 2
            }
            if (normLine.startsWith("$targetNorm ") || normFull.contains(targetNorm)) {
                return 1
            }
        }
        return 0
    }

    private fun triggerNodeClick(node: UiNodeSnapshot): Boolean {
        if (node.performClick()) return true
        val vr = node.viewRef
        if (vr != null && !node.bounds.isEmpty) {
            val root = vr.rootView ?: vr
            val rootLoc = IntArray(2)
            root.getLocationOnScreen(rootLoc)
            val x = (node.bounds.centerX() - rootLoc[0]).toFloat()
            val y = (node.bounds.centerY() - rootLoc[1]).toFloat()
            if (x >= 0f && y >= 0f) {
                val now = SystemClock.uptimeMillis()
                val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
                val up = MotionEvent.obtain(now, now + 35L, MotionEvent.ACTION_UP, x, y, 0)
                val dispatched = runCatching {
                    root.dispatchTouchEvent(down)
                    root.dispatchTouchEvent(up)
                }.getOrDefault(false)
                down.recycle()
                up.recycle()
                if (dispatched) return true
            }
        }
        return false
    }

    private fun hasClickableAncestor(view: View?): Boolean {
        var cur: View? = view
        for (i in 0..4) {
            if (cur == null) return false
            if (cur.isClickable) return true
            cur = cur.parent as? View
        }
        return false
    }

    private fun isDescendantOf(child: View?, ancestor: View?): Boolean {
        if (child == null || ancestor == null) return false
        var cur: Any? = child
        var guard = 0
        while (cur is View && guard < 18) {
            if (cur === ancestor) return true
            cur = cur.parent
            guard++
        }
        return false
    }

    private fun focusAndPlaceCaretAtEnd(editText: EditText) {
        runCatching {
            editText.requestFocus()
            editText.setSelection(editText.text?.length ?: 0)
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

    /**
     * Crisp Material 3 stroked `@` symbol drawable (matches Web SVG geometry 1:1).
     */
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

            // Inner circle (cx=12, cy=12, r=4)
            canvas.drawCircle(cx, cy, 4f * scale, paint)

            // Outer open ring: from 0 deg clockwise to ~315 deg (leaving bottom-right gap)
            val rOuter = 9.2f * scale
            outerArc.set(cx - rOuter, cy - rOuter, cx + rOuter, cy + rOuter)
            path.reset()
            // Start at (16, 8) -> down to (16, 13) -> bottom curve to (21.2, 13) -> up to (21.2, 12) -> arc around to bottom-right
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
    }
}
