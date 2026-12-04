package dev.nonlog.geminicompanion.xposed

import android.app.Activity
import android.app.Dialog
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Gemini Material 3 Bottom Sheet helper — neutral Gemini monochrome palette with
 * real swipe-down-to-dismiss drag gesture on the handle/header area.
 */
object GeminiSheetHelper {
    data class Palette(
        val dark: Boolean,
        val surface: Int,
        val surfaceContainer: Int,
        val surfaceHigh: Int,
        val textPrimary: Int,
        val textSecondary: Int,
        val primary: Int,
        val primaryContainer: Int,
        val onPrimaryContainer: Int,
        val outline: Int,
        val danger: Int,
    )

    fun palette(activity: Activity): Palette {
        val dark = (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        return if (dark) {
            Palette(
                dark = true,
                surface = Color.parseColor("#1E1F20"),
                surfaceContainer = Color.parseColor("#282A2C"),
                surfaceHigh = Color.parseColor("#333537"),
                textPrimary = Color.parseColor("#E3E3E3"),
                textSecondary = Color.parseColor("#9AA0A6"),
                primary = Color.parseColor("#E3E3E3"),
                primaryContainer = Color.parseColor("#E3E3E3"),
                onPrimaryContainer = Color.parseColor("#131314"),
                outline = Color.parseColor("#3C4043"),
                danger = Color.parseColor("#F28B82"),
            )
        } else {
            Palette(
                dark = false,
                surface = Color.parseColor("#FFFFFF"),
                surfaceContainer = Color.parseColor("#F4F4F4"),
                surfaceHigh = Color.parseColor("#E8EAED"),
                textPrimary = Color.parseColor("#1F1F1F"),
                textSecondary = Color.parseColor("#5F6368"),
                primary = Color.parseColor("#1F1F1F"),
                primaryContainer = Color.parseColor("#1F1F1F"),
                onPrimaryContainer = Color.parseColor("#FFFFFF"),
                outline = Color.parseColor("#E0E2E5"),
                danger = Color.parseColor("#B3261E"),
            )
        }
    }

    fun dp(activity: Activity, v: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v, activity.resources.displayMetrics
    ).toInt()

    fun showBottomSheet(
        activity: Activity,
        title: String,
        subtitle: String? = null,
        buildContent: (dialog: Dialog, body: LinearLayout, p: Palette) -> Unit,
    ): Dialog {
        val p = palette(activity)
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        var dragStartY = 0f
        var dragging = false
        val touchSlop = android.view.ViewConfiguration.get(activity).scaledTouchSlop.toFloat()
        val dismissThreshold = dp(activity, 72f).toFloat()
        var scrollRef: ScrollView? = null

        val root = object : LinearLayout(activity) {
            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        dragStartY = ev.rawY
                        dragging = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = ev.rawY - dragStartY
                        val atTop = (scrollRef?.scrollY ?: 0) <= 0
                        if (atTop && dy > touchSlop) {
                            dragging = true
                            return true
                        }
                    }
                }
                return super.onInterceptTouchEvent(ev)
            }

            override fun onTouchEvent(event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        dragStartY = event.rawY
                        dragging = true
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = (event.rawY - dragStartY).coerceAtLeast(0f)
                        translationY = dy
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        dragging = false
                        if (translationY >= dismissThreshold) {
                            animate()
                                .translationY(height.toFloat().coerceAtLeast(600f))
                                .setDuration(160L)
                                .withEndAction { runCatching { dialog.dismiss() } }
                                .start()
                        } else {
                            animate().translationY(0f).setDuration(160L).start()
                        }
                        return true
                    }
                }
                return super.onTouchEvent(event)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(p.surface)
                val r = dp(activity, 28f).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            setPadding(dp(activity, 22f), dp(activity, 10f), dp(activity, 22f), dp(activity, 26f))
        }

        val handle = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(activity, 36f), dp(activity, 4f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(activity, 2f)
                bottomMargin = dp(activity, 16f)
            }
            background = GradientDrawable().apply {
                setColor(p.outline)
                cornerRadius = dp(activity, 99f).toFloat()
            }
        }
        root.addView(handle)

        val titleTv = TextView(activity).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(p.textPrimary)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(activity, if (subtitle.isNullOrBlank()) 14f else 4f) }
        }
        root.addView(titleTv)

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
            root.addView(subTv)
        }

        val scroll = ScrollView(activity).apply {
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
        root.addView(scroll)

        buildContent(dialog, body, p)

        dialog.setContentView(root)
        dialog.setCanceledOnTouchOutside(true)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.45f)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            @Suppress("DEPRECATION")
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        dialog.show()
        return dialog
    }

    fun makePillButton(
        activity: Activity,
        label: String,
        p: Palette,
        primary: Boolean = false,
        danger: Boolean = false,
        onClick: () -> Unit,
    ): TextView = TextView(activity).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
        setPadding(dp(activity, 18f), dp(activity, 11f), dp(activity, 18f), dp(activity, 11f))
        when {
            primary -> {
                setTextColor(p.onPrimaryContainer)
                background = GradientDrawable().apply {
                    setColor(p.primaryContainer)
                    cornerRadius = dp(activity, 99f).toFloat()
                }
            }
            danger -> {
                setTextColor(p.danger)
                background = GradientDrawable().apply {
                    setColor(p.surfaceContainer)
                    cornerRadius = dp(activity, 99f).toFloat()
                }
            }
            else -> {
                setTextColor(p.textPrimary)
                background = GradientDrawable().apply {
                    setColor(p.surfaceContainer)
                    cornerRadius = dp(activity, 99f).toFloat()
                }
            }
        }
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
        setPadding(dp(activity, 14f), dp(activity, 12f), dp(activity, 14f), dp(activity, 12f))
        background = GradientDrawable().apply {
            setColor(p.surfaceContainer)
            cornerRadius = dp(activity, 14f).toFloat()
            setStroke(dp(activity, 1f), p.outline)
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
        onClick: () -> Unit,
    ): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(activity, 14f), dp(activity, 13f), dp(activity, 14f), dp(activity, 13f))
        background = GradientDrawable().apply {
            setColor(p.surfaceContainer)
            cornerRadius = dp(activity, 14f).toFloat()
        }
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
            setTextColor(if (danger) p.danger else p.textPrimary)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (!trailing.isNullOrBlank()) {
            addView(TextView(activity).apply {
                text = trailing
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(p.textSecondary)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            })
        }
    }
}
