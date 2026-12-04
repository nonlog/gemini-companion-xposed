package dev.nonlog.geminicompanion.xposed

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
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
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher

/**
 * Authentic Google / Gemini Material 3 Modal Bottom Sheet:
 * - Mounted directly inside MainActivity's edge-to-edge decorView (zero secondary Dialog Window),
 *   eliminating status/navigation bar window-focus flicker completely and extending the sheet
 *   surface seamlessly behind the bottom gesture pill (小白条) with zero gray contrast bar.
 * - Authentic Google Material 3 Blue (#0B57D0 light / #A8C7FA dark, tonal #D3E3FD / #004A77).
 * - Full-sheet 1:1 finger-tracking swipe-down-to-dismiss with fling velocity + scrim fade.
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
                surface = Color.parseColor("#1E1F20"),
                surfaceContainer = Color.parseColor("#282A2C"),
                surfaceHigh = Color.parseColor("#333537"),
                textPrimary = Color.parseColor("#E3E3E3"),
                textSecondary = Color.parseColor("#C4C7C5"),
                primary = Color.parseColor("#A8C7FA"),
                onPrimary = Color.parseColor("#062E6F"),
                primaryContainer = Color.parseColor("#004A77"),
                onPrimaryContainer = Color.parseColor("#D3E3FD"),
                outline = Color.parseColor("#444746"),
                outlineSubtle = Color.parseColor("#333537"),
                danger = Color.parseColor("#F28B82"),
                dangerContainer = Color.parseColor("#3C201E"),
                ripple = Color.parseColor("#26A8C7FA"),
            )
        } else {
            Palette(
                dark = false,
                surface = Color.parseColor("#FFFFFF"),
                surfaceContainer = Color.parseColor("#F0F4F9"),
                surfaceHigh = Color.parseColor("#E9EEF6"),
                textPrimary = Color.parseColor("#1F1F1F"),
                textSecondary = Color.parseColor("#444746"),
                primary = Color.parseColor("#0B57D0"),
                onPrimary = Color.parseColor("#FFFFFF"),
                primaryContainer = Color.parseColor("#D3E3FD"),
                onPrimaryContainer = Color.parseColor("#041E49"),
                outline = Color.parseColor("#C4C7C5"),
                outlineSubtle = Color.parseColor("#DDE3EA"),
                danger = Color.parseColor("#B3261E"),
                dangerContainer = Color.parseColor("#F9DEDC"),
                ripple = Color.parseColor("#1F0B57D0"),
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
        title: String,
        subtitle: String? = null,
        buildContent: (sheet: SheetHandle, body: LinearLayout, p: Palette) -> Unit,
    ): SheetHandle {
        activeHandle?.dismiss()

        val decor = activity.window?.decorView as? ViewGroup
            ?: return object : SheetHandle { override fun dismiss() {} }

        val p = palette(activity)
        val maxScrimAlpha = if (p.dark) 0.56f else 0.42f
        val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop.toFloat()
        val dismissThreshold = dp(activity, 64f).toFloat()

        var dismissed = false
        var scrollRef: ScrollView? = null
        var backCallback: Any? = null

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
                val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                overlayContainer.findFocus()?.let { focused ->
                    imm?.hideSoftInputFromWindow(focused.windowToken, 0)
                    focused.clearFocus()
                }
            }
            runCatching { decor.removeView(overlayContainer) }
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
        var dragging = false
        var velocityTracker: VelocityTracker? = null

        sheetCard = object : LinearLayout(activity) {
            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        dragStartY = ev.rawY
                        dragging = false
                        velocityTracker?.recycle()
                        velocityTracker = VelocityTracker.obtain()?.also { it.addMovement(ev) }
                    }
                    MotionEvent.ACTION_MOVE -> {
                        velocityTracker?.addMovement(ev)
                        val dy = ev.rawY - dragStartY
                        val atTop = (scrollRef?.scrollY ?: 0) <= 0
                        if (atTop && dy > touchSlop) {
                            dragging = true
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
                        dragging = true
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
                        dragging = false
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
                val r = dp(activity, 28f).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            val basePadH = dp(activity, 22f)
            val basePadTop = dp(activity, 12f)
            val basePadBottom = dp(activity, 20f)
            setPadding(basePadH, basePadTop, basePadH, basePadBottom + dp(activity, 16f))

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
                v.setPadding(basePadH, basePadTop, basePadH, basePadBottom + extraBottom)
                insets
            }

            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            )
        }

        // Material 3 standard 32x4dp drag handle
        val handlePill = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(activity, 32f), dp(activity, 4f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(activity, 2f)
                bottomMargin = dp(activity, 16f)
            }
            background = GradientDrawable().apply {
                setColor(p.outline)
                alpha = 140
                cornerRadius = dp(activity, 99f).toFloat()
            }
        }
        sheetCard.addView(handlePill)

        val titleTv = TextView(activity).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.create("google-sans-medium", Typeface.NORMAL)
            setTextColor(p.textPrimary)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(activity, if (subtitle.isNullOrBlank()) 14f else 4f) }
        }
        sheetCard.addView(titleTv)

        if (!subtitle.isNullOrBlank()) {
            val subTv = TextView(activity).apply {
                text = subtitle
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(p.textSecondary)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(activity, 14f) }
            }
            sheetCard.addView(subTv)
        }

        val maxScrollHeight = (activity.resources.displayMetrics.heightPixels * 0.62f).toInt()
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
            isFocusableInTouchMode = true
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
        overlayContainer.requestFocus()

        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220L
            interpolator = DecelerateInterpolator(1.8f)
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                scrimView.alpha = maxScrimAlpha * f
            }
            start()
        }
        sheetCard.animate()
            .translationY(0f)
            .setDuration(220L)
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
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        typeface = Typeface.create("google-sans-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
        setPadding(dp(activity, 18f), dp(activity, 12f), dp(activity, 18f), dp(activity, 12f))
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
                setTextColor(p.textPrimary)
                bgColor = p.surfaceContainer
            }
        }
        val shape = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = dp(activity, 99f).toFloat()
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
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
        setTextColor(p.textPrimary)
        setHintTextColor(p.textSecondary)
        setPadding(dp(activity, 16f), dp(activity, 13f), dp(activity, 16f), dp(activity, 13f))
        val normalBg = GradientDrawable().apply {
            setColor(p.surfaceContainer)
            cornerRadius = dp(activity, 14f).toFloat()
            setStroke(dp(activity, 1f), p.outlineSubtle)
        }
        background = normalBg
        setOnFocusChangeListener { _, hasFocus ->
            background = GradientDrawable().apply {
                setColor(p.surfaceContainer)
                cornerRadius = dp(activity, 14f).toFloat()
                setStroke(dp(activity, if (hasFocus) 2f else 1f), if (hasFocus) p.primary else p.outlineSubtle)
            }
        }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(activity, 10f) }
    }

    fun makeSheetListRow(
        activity: Activity,
        label: String,
        p: Palette,
        trailing: String? = null,
        danger: Boolean = false,
        highlighted: Boolean = false,
        onClick: () -> Unit,
    ): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(activity, 16f), dp(activity, 14f), dp(activity, 16f), dp(activity, 14f))
        val shape = GradientDrawable().apply {
            setColor(if (highlighted) p.primaryContainer else p.surfaceContainer)
            cornerRadius = dp(activity, 16f).toFloat()
        }
        background = withRipple(shape, p.ripple)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(activity, 8f) }
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }

        addView(TextView(activity).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTextColor(
                when {
                    danger -> p.danger
                    highlighted -> p.onPrimaryContainer
                    else -> p.textPrimary
                }
            )
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (!trailing.isNullOrBlank()) {
            addView(TextView(activity).apply {
                text = trailing
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(if (highlighted) p.onPrimaryContainer else p.textSecondary)
                typeface = Typeface.create("google-sans-medium", Typeface.NORMAL)
                setPadding(dp(activity, 10f), 0, 0, 0)
            })
        }
    }
}
