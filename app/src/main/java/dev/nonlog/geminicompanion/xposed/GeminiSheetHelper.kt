package dev.nonlog.geminicompanion.xposed

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import java.lang.ref.WeakReference

/**
 * Pixel-exact replica of Google Gemini Android's native Lumi ModalBottomSheet (`ckzz` / `bmgw`):
 * - Surface `#1C1C1C` (dark) / `#F8FAFD` (light), `52dp` top corner radius.
 * - `52dp × 5dp` opaque `#999999` drag handle (`12dp` top margin, `24dp` bottom margin when headerless).
 * - Action sheets omit title/subtitle headers (identical to long-pressing any conversation in `All`).
 * - Flat borderless `56dp` rows with `24dp` horizontal padding, `24dp` leading Lumi icon (`16dp` gap),
 *   `17.5sp` `google-sans` regular `#F2F2F2` label, and neutral `#F2F2F2` Delete row.
 */
object GeminiSheetHelper {
    interface SheetHandle {
        fun dismiss()
    }

    data class Palette(
        val dark: Boolean,
        val surface: Int,
        val surfaceContainer: Int,
        val surfaceHigh: Int,
        val handleColor: Int,
        val textPrimary: Int,
        val textSecondary: Int,
        val primary: Int,
        val onPrimary: Int,
        val primaryContainer: Int,
        val onPrimaryContainer: Int,
        val outline: Int,
        val outlineSubtle: Int,
        val danger: Int,
        val dangerContainer: Int,
        val ripple: Int,
    )

    private var activeHandle: SheetHandle? = null

    fun palette(activity: Activity): Palette {
        val dark = (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        return if (dark) {
            Palette(
                dark = true,
                surface = Color.parseColor("#1C1C1C"),
                surfaceContainer = Color.parseColor("#262729"),
                surfaceHigh = Color.parseColor("#323336"),
                handleColor = Color.parseColor("#999999"),
                textPrimary = Color.parseColor("#F2F2F2"),
                textSecondary = Color.parseColor("#C4C7C5"),
                primary = Color.parseColor("#A8C7FA"),
                onPrimary = Color.parseColor("#062E6F"),
                primaryContainer = Color.parseColor("#004A77"),
                onPrimaryContainer = Color.parseColor("#D3E3FD"),
                outline = Color.parseColor("#8E918F"),
                outlineSubtle = Color.parseColor("#444746"),
                danger = Color.parseColor("#F28B82"),
                dangerContainer = Color.parseColor("#3C201E"),
                ripple = Color.parseColor("#1FF2F2F2"),
            )
        } else {
            Palette(
                dark = false,
                surface = Color.parseColor("#F8FAFD"),
                surfaceContainer = Color.parseColor("#EEF2F8"),
                surfaceHigh = Color.parseColor("#E3E9F2"),
                handleColor = Color.parseColor("#747775"),
                textPrimary = Color.parseColor("#1F1F1F"),
                textSecondary = Color.parseColor("#444746"),
                primary = Color.parseColor("#0B57D0"),
                onPrimary = Color.parseColor("#FFFFFF"),
                primaryContainer = Color.parseColor("#D3E3FD"),
                onPrimaryContainer = Color.parseColor("#041E49"),
                outline = Color.parseColor("#747775"),
                outlineSubtle = Color.parseColor("#C4C7C5"),
                danger = Color.parseColor("#B3261E"),
                dangerContainer = Color.parseColor("#F9DEDC"),
                ripple = Color.parseColor("#141F1F1F"),
            )
        }
    }

    fun dp(activity: Activity, v: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v, activity.resources.displayMetrics
    ).toInt()

    private fun withRipple(bg: GradientDrawable, rippleColor: Int): RippleDrawable {
        val mask = GradientDrawable().apply {
            shape = bg.shape
            cornerRadii = bg.cornerRadii
            cornerRadius = bg.cornerRadius
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(rippleColor), bg, mask)
    }

    fun showBottomSheet(
        activity: Activity,
        title: String? = null,
        subtitle: String? = null,
        edgeToEdgeList: Boolean = false,
        buildContent: (sheet: SheetHandle, body: LinearLayout, p: Palette) -> Unit,
    ): SheetHandle {
        activeHandle?.dismiss()

        val decor = activity.window?.decorView as? ViewGroup
            ?: return object : SheetHandle { override fun dismiss() {} }

        val p = palette(activity)
        val maxScrimAlpha = if (p.dark) 0.60f else 0.40f
        val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop.toFloat()
        val dismissThreshold = dp(activity, 64f).toFloat()

        var dismissed = false
        var scrollRef: ScrollView? = null
        var backCallback: Any? = null
        val prevFocusedEdit = WeakReference(activity.currentFocus as? EditText)
        fun hasEditTextChild(vg: ViewGroup): Boolean {
            for (i in 0 until vg.childCount) {
                val c = vg.getChildAt(i)
                if (c is EditText) return true
                if (c is ViewGroup && hasEditTextChild(c)) return true
            }
            return false
        }

        val scrimView = View(activity).apply {
            setBackgroundColor(Color.BLACK)
            alpha = 0f
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        lateinit var overlayContainer: FrameLayout
        lateinit var sheetCard: LinearLayout

        fun finishRemove() {
            if (Build.VERSION.SDK_INT >= 33 && backCallback != null) {
                runCatching {
                    activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(backCallback as OnBackInvokedCallback)
                }
                backCallback = null
            }
            runCatching {
                val focused = overlayContainer.findFocus()
                if (focused is EditText) {
                    val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.hideSoftInputFromWindow(focused.windowToken, 0)
                }
                focused?.clearFocus()
            }
            runCatching { decor.removeView(overlayContainer) }
            prevFocusedEdit.get()?.takeIf { it.isAttachedToWindow && it.isShown }?.let { ed ->
                ed.post {
                    runCatching {
                        if (ed.isAttachedToWindow && ed.isShown) {
                            ed.isCursorVisible = true
                            if (!ed.hasFocus()) ed.requestFocus()
                        }
                    }
                }
            }
        }

        val handleObj = object : SheetHandle {
            override fun dismiss() {
                if (dismissed) return
                dismissed = true
                if (activeHandle === this) activeHandle = null
                val slideDist = sheetCard.height.takeIf { it > 0 }?.toFloat() ?: dp(activity, 420f).toFloat()
                scrimView.animate().alpha(0f).setDuration(180L).start()
                sheetCard.animate()
                    .translationY(slideDist)
                    .setDuration(190L)
                    .setInterpolator(DecelerateInterpolator(1.5f))
                    .withEndAction { finishRemove() }
                    .start()
            }
        }
        activeHandle = handleObj

        scrimView.setOnClickListener { handleObj.dismiss() }

        var dragStartY = 0f
        var velocityTracker: VelocityTracker? = null

        val hasHeader = !title.isNullOrBlank() || !subtitle.isNullOrBlank()
        val padH = if (edgeToEdgeList) 0 else dp(activity, 24f)
        val basePadTop = dp(activity, 12f)
        val basePadBottom = dp(activity, if (edgeToEdgeList) 6f else 14f)

        sheetCard = object : LinearLayout(activity) {
            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        dragStartY = ev.rawY
                        velocityTracker?.recycle()
                        velocityTracker = VelocityTracker.obtain()?.also { it.addMovement(ev) }
                    }
                    MotionEvent.ACTION_MOVE -> {
                        velocityTracker?.addMovement(ev)
                        val dy = ev.rawY - dragStartY
                        val atTop = (scrollRef?.scrollY ?: 0) <= 0
                        if (atTop && dy > touchSlop) {
                            return true
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        velocityTracker?.recycle()
                        velocityTracker = null
                    }
                }
                return super.onInterceptTouchEvent(ev)
            }

            override fun onTouchEvent(event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        dragStartY = event.rawY
                        velocityTracker?.recycle()
                        velocityTracker = VelocityTracker.obtain()?.also { it.addMovement(event) }
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        velocityTracker?.addMovement(event)
                        val dy = (event.rawY - dragStartY).coerceAtLeast(0f)
                        translationY = dy
                        val h = height.coerceAtLeast(dp(activity, 280f)).toFloat()
                        scrimView.alpha = (maxScrimAlpha * (1f - (dy / h).coerceIn(0f, 1f)))
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        velocityTracker?.addMovement(event)
                        velocityTracker?.computeCurrentVelocity(1000)
                        val vy = velocityTracker?.yVelocity ?: 0f
                        velocityTracker?.recycle()
                        velocityTracker = null
                        if (translationY >= dismissThreshold || vy >= 750f) {
                            handleObj.dismiss()
                        } else {
                            animate()
                                .translationY(0f)
                                .setDuration(180L)
                                .setInterpolator(DecelerateInterpolator(1.6f))
                                .start()
                            scrimView.animate().alpha(maxScrimAlpha).setDuration(180L).start()
                        }
                        return true
                    }
                }
                return super.onTouchEvent(event)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            elevation = dp(activity, 16f).toFloat()
            background = GradientDrawable().apply {
                setColor(p.surface)
                val r = dp(activity, 48f).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            setPadding(padH, basePadTop, padH, basePadBottom + dp(activity, 16f))

            setOnApplyWindowInsetsListener { v, insets ->
                val navBottom = if (Build.VERSION.SDK_INT >= 30) {
                    insets.getInsets(WindowInsets.Type.navigationBars()).bottom
                } else {
                    @Suppress("DEPRECATION")
                    insets.systemWindowInsetBottom
                }
                val imeBottom = if (Build.VERSION.SDK_INT >= 30) {
                    insets.getInsets(WindowInsets.Type.ime()).bottom
                } else {
                    0
                }
                val extraBottom = kotlin.math.max(navBottom, imeBottom)
                v.setPadding(padH, basePadTop, padH, basePadBottom + extraBottom)
                insets
            }

            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            )
        }

        // Authentic Gemini Lumi 52x5dp opaque #999999 drag handle
        val handlePill = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(activity, 52f), dp(activity, 5f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(activity, 2f)
                bottomMargin = dp(activity, if (!hasHeader) 24f else 16f)
            }
            background = GradientDrawable().apply {
                setColor(p.handleColor)
                cornerRadius = dp(activity, 99f).toFloat()
            }
        }
        sheetCard.addView(handlePill)

        val headerPadH = if (edgeToEdgeList) dp(activity, 24f) else 0
        if (!title.isNullOrBlank()) {
            val titleTv = TextView(activity).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
                typeface = Typeface.create("google-sans-medium", Typeface.NORMAL)
                setTextColor(p.textPrimary)
                setPadding(headerPadH, 0, headerPadH, 0)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(activity, if (subtitle.isNullOrBlank()) 12f else 4f) }
            }
            sheetCard.addView(titleTv)
        }

        if (!subtitle.isNullOrBlank()) {
            val subTv = TextView(activity).apply {
                text = subtitle
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTextColor(p.textSecondary)
                setPadding(headerPadH, 0, headerPadH, 0)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(activity, 12f) }
            }
            sheetCard.addView(subTv)
        }

        val maxScrollHeight = (activity.resources.displayMetrics.heightPixels * 0.72f).toInt()
        val scroll = object : ScrollView(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val cappedSpec = MeasureSpec.makeMeasureSpec(maxScrollHeight, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, cappedSpec)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            isVerticalScrollBarEnabled = false
        }.also { scrollRef = it }

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        scroll.addView(body)
        sheetCard.addView(scroll)

        buildContent(handleObj, body, p)

        overlayContainer = object : FrameLayout(activity) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    handleObj.dismiss()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            elevation = dp(activity, 32f).toFloat()
            val needsFocus = Build.VERSION.SDK_INT < 33 || hasEditTextChild(body)
            isFocusableInTouchMode = needsFocus
            isFocusable = needsFocus
            addView(scrimView)
            addView(sheetCard)
        }

        if (Build.VERSION.SDK_INT >= 33) {
            runCatching {
                val cb = OnBackInvokedCallback { handleObj.dismiss() }
                activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_OVERLAY,
                    cb,
                )
                backCallback = cb
            }
        }

        sheetCard.translationY = dp(activity, 360f).toFloat()
        decor.addView(overlayContainer)
        overlayContainer.bringToFront()
        overlayContainer.requestApplyInsets()
        if (overlayContainer.isFocusableInTouchMode && !hasEditTextChild(body)) overlayContainer.requestFocus()

        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 210L
            interpolator = DecelerateInterpolator(1.8f)
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                scrimView.alpha = maxScrimAlpha * f
            }
            start()
        }
        sheetCard.animate()
            .translationY(0f)
            .setDuration(210L)
            .setInterpolator(DecelerateInterpolator(1.8f))
            .start()

        return handleObj
    }

    fun makePillButton(
        activity: Activity,
        label: String,
        p: Palette,
        primary: Boolean = false,
        tonal: Boolean = false,
        danger: Boolean = false,
        onClick: () -> Unit,
    ): TextView = TextView(activity).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
        typeface = Typeface.create("google-sans-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
        minHeight = dp(activity, 46f)
        setPadding(dp(activity, 18f), dp(activity, 11f), dp(activity, 18f), dp(activity, 11f))
        val bgColor: Int
        when {
            primary -> {
                setTextColor(p.onPrimary)
                bgColor = p.primary
            }
            tonal -> {
                setTextColor(p.onPrimaryContainer)
                bgColor = p.primaryContainer
            }
            danger -> {
                setTextColor(p.danger)
                bgColor = p.dangerContainer
            }
            else -> {
                setTextColor(p.primary)
                bgColor = Color.TRANSPARENT
            }
        }
        val shape = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = dp(activity, 99f).toFloat()
            if (!primary && !tonal && !danger) {
                setStroke(dp(activity, 1f), p.outlineSubtle)
            }
        }
        background = withRipple(shape, p.ripple)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    fun makeOutlinedInput(
        activity: Activity,
        hintText: String,
        initialValue: String,
        p: Palette,
        inputTypeFlags: Int = android.text.InputType.TYPE_CLASS_TEXT,
    ): EditText = EditText(activity).apply {
        hint = hintText
        setText(initialValue)
        inputType = inputTypeFlags
        setSingleLine(true)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
        setTextColor(p.textPrimary)
        setHintTextColor(p.textSecondary)
        setPadding(dp(activity, 16f), dp(activity, 14f), dp(activity, 16f), dp(activity, 14f))
        val normalBg = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = dp(activity, 14f).toFloat()
            setStroke(dp(activity, 1f), p.outline)
        }
        background = normalBg
        setOnFocusChangeListener { _, hasFocus ->
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = dp(activity, 14f).toFloat()
                setStroke(dp(activity, if (hasFocus) 2f else 1f), if (hasFocus) p.primary else p.outline)
            }
        }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(activity, 12f) }
    }

    /**
     * Exact 1:1 replica of Google Gemini Android's `bmgw.e` Compose action sheet item:
     * flat borderless `56dp` height, `24dp` horizontal padding, `24dp` leading Lumi icon
     * with `16dp` gap, `17.5sp` `google-sans` regular `#F2F2F2` label, and subtle M3 ripple.
     */
    fun makeSheetListRow(
        activity: Activity,
        label: String,
        p: Palette,
        icon: Drawable? = null,
        trailing: String? = null,
        danger: Boolean = false,
        highlighted: Boolean = false,
        onClick: () -> Unit,
    ): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(activity, 56f)
        setPadding(dp(activity, 24f), dp(activity, 14f), dp(activity, 24f), dp(activity, 14f))
        val shape = GradientDrawable().apply {
            setColor(if (highlighted) p.surfaceContainer else Color.TRANSPARENT)
            cornerRadius = dp(activity, 4f).toFloat()
        }
        background = withRipple(shape, p.ripple)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }

        val fgColor = when {
            danger -> p.danger
            highlighted -> p.primary
            else -> p.textPrimary
        }

        if (icon != null) {
            icon.setTint(fgColor)
            addView(ImageView(activity).apply {
                setImageDrawable(icon)
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(dp(activity, 24f), dp(activity, 24f)).apply {
                    marginEnd = dp(activity, 16f)
                }
            })
        }

        addView(TextView(activity).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17.5f)
            typeface = Typeface.create(if (highlighted) "google-sans-medium" else "google-sans", Typeface.NORMAL)
            setTextColor(fgColor)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (!trailing.isNullOrBlank()) {
            addView(TextView(activity).apply {
                text = trailing
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(if (highlighted) p.primary else p.textSecondary)
                typeface = Typeface.create("google-sans-medium", Typeface.NORMAL)
                setPadding(dp(activity, 12f), 0, 0, 0)
            })
        }
    }

    fun makeCheckableSheetRow(
        activity: Activity,
        label: String,
        p: Palette,
        icon: Drawable? = null,
        checkIcon: Drawable? = null,
        initiallyChecked: Boolean = false,
        onToggle: (Boolean) -> Unit,
    ): LinearLayout = LinearLayout(activity).apply {
        var checked = initiallyChecked
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(activity, 56f)
        setPadding(dp(activity, 24f), dp(activity, 14f), dp(activity, 24f), dp(activity, 14f))

        val shape = GradientDrawable().apply {
            setColor(if (checked) p.surfaceContainer else Color.TRANSPARENT)
            cornerRadius = dp(activity, 4f).toFloat()
        }
        background = withRipple(shape, p.ripple)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        isClickable = true
        isFocusable = true

        val leadIv = if (icon != null) {
            ImageView(activity).apply {
                setImageDrawable(icon)
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(dp(activity, 24f), dp(activity, 24f)).apply {
                    marginEnd = dp(activity, 16f)
                }
            }.also { addView(it) }
        } else {
            null
        }

        val titleTv = TextView(activity).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17.5f)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        addView(titleTv)

        val trailingCheckView: android.view.View = if (checkIcon != null) {
            ImageView(activity).apply {
                checkIcon.setTint(p.primary)
                setImageDrawable(checkIcon)
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(dp(activity, 22f), dp(activity, 22f)).apply {
                    marginStart = dp(activity, 12f)
                }
            }
        } else {
            TextView(activity).apply {
                text = "✓"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTextColor(p.primary)
                typeface = Typeface.create("google-sans-medium", Typeface.NORMAL)
                setPadding(dp(activity, 12f), 0, 0, 0)
            }
        }
        addView(trailingCheckView)

        fun applyVisualState() {
            val fgColor = if (checked) p.primary else p.textPrimary
            shape.setColor(if (checked) p.surfaceContainer else Color.TRANSPARENT)
            leadIv?.drawable?.setTint(fgColor)
            titleTv.setTextColor(fgColor)
            titleTv.typeface = Typeface.create(if (checked) "google-sans-medium" else "google-sans", Typeface.NORMAL)
            trailingCheckView.visibility = if (checked) android.view.View.VISIBLE else android.view.View.INVISIBLE
        }
        applyVisualState()

        setOnClickListener {
            checked = !checked
            applyVisualState()
            onToggle(checked)
        }
    }
}
