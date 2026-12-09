package dev.nonlog.geminicompanion.xposed

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import dev.nonlog.geminicompanion.model.CompanionSettings
import dev.nonlog.geminicompanion.model.QuotaParser
import dev.nonlog.geminicompanion.model.QuotaSnapshot
import dev.nonlog.geminicompanion.model.QuotaWindow
import dev.nonlog.geminicompanion.storage.CompanionBridge

class QuotaCardOverlay(
    private val activity: Activity,
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
    private val onSettingsChanged: (CompanionSettings) -> Unit,
) {
    private var badgeContainer: FrameLayout? = null
    private var ringView: DualRingQuotaView? = null
    private var lastRenderedDark: Boolean? = null
    private var latestQuota: QuotaSnapshot? = null

    private var lockedRelLeft: Int = -1
    private var lockedRelTop: Int = -1
    private var lockedDrawerWidth: Int = -1
    private var lockedDrawerHeight: Int = -1

    private class DualRingQuotaView(context: Context) : View(context) {
        private val outerTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val innerTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val outerArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val innerArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val outerOval = RectF()
        private val innerOval = RectF()

        private var outerSweep: Float = 0f
        private var innerSweep: Float = 0f
        private var hasData: Boolean = false

        private fun dpF(v: Float): Float = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics
        )

        fun update(
            outerPct: Int?,
            innerPct: Int?,
            outerColor: Int,
            innerColor: Int,
            trackColor: Int,
        ) {
            val stroke = dpF(2.7f)
            outerTrackPaint.strokeWidth = stroke
            innerTrackPaint.strokeWidth = stroke
            outerArcPaint.strokeWidth = stroke
            innerArcPaint.strokeWidth = stroke
            outerTrackPaint.color = trackColor
            innerTrackPaint.color = trackColor
            outerArcPaint.color = outerColor
            innerArcPaint.color = innerColor
            hasData = outerPct != null || innerPct != null
            outerSweep = when {
                outerPct == null || outerPct <= 0 -> 0f
                outerPct >= 100 -> 360f
                else -> (360f * (outerPct / 100f)).coerceIn(10f, 360f)
            }
            innerSweep = when {
                innerPct == null || innerPct <= 0 -> 0f
                innerPct >= 100 -> 360f
                else -> (360f * (innerPct / 100f)).coerceIn(14f, 360f)
            }
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val outerR = dpF(10.5f)
            val innerR = dpF(5.8f)

            outerTrackPaint.alpha = if (hasData) 255 else 150
            innerTrackPaint.alpha = if (hasData) 255 else 150
            canvas.drawCircle(cx, cy, outerR, outerTrackPaint)
            canvas.drawCircle(cx, cy, innerR, innerTrackPaint)

            if (outerSweep > 0f) {
                outerOval.set(cx - outerR, cy - outerR, cx + outerR, cy + outerR)
                canvas.drawArc(outerOval, -90f, outerSweep, false, outerArcPaint)
            }
            if (innerSweep > 0f) {
                innerOval.set(cx - innerR, cy - innerR, cx + innerR, cy + innerR)
                canvas.drawArc(innerOval, -90f, innerSweep, false, innerArcPaint)
            }
        }
    }

    fun loadInitial() {
        val cached = CompanionBridge.loadQuota(activity)
        latestQuota = if (cached != null && isPollutedTier0(cached)) null else cached
    }

    private fun isPollutedTier0(snap: QuotaSnapshot): Boolean {
        val isTier0 = snap.tier.equals("TIER0", ignoreCase = true)
        val allZero = (snap.fiveHour?.usedPct ?: 0) == 0 && (snap.weekly?.usedPct ?: 0) == 0
        return isTier0 && allZero
    }

    fun onQuotaUpdated(snap: QuotaSnapshot) {
        if (isPollutedTier0(snap)) return
        latestQuota = snap
        renderBadge(CompanionBridge.loadSettings(activity))
    }

    fun onNativeUsageNodesObserved(nodes: List<UiNodeSnapshot>) {
        val lines = nodes.mapNotNull { it.text.takeIf { s -> s.isNotBlank() } }
        val parsed = QuotaParser.parseNativeUsageLines(lines) ?: return
        if (isPollutedTier0(parsed)) return

        val prev = latestQuota
        if (prev != null &&
            prev.source == "native_viewmodel" &&
            prev.fiveHour?.usedPct == parsed.fiveHour?.usedPct &&
            prev.weekly?.usedPct == parsed.weekly?.usedPct
        ) {
            return
        }

        val changed = prev == null ||
            prev.tier != parsed.tier ||
            prev.fiveHour?.usedPct != parsed.fiveHour?.usedPct ||
            prev.weekly?.usedPct != parsed.weekly?.usedPct ||
            prev.fiveHour?.resetLabel != parsed.fiveHour?.resetLabel ||
            prev.weekly?.resetLabel != parsed.weekly?.resetLabel
        if (changed) {
            latestQuota = parsed
            CompanionBridge.saveQuota(activity, parsed)
            renderBadge(CompanionBridge.loadSettings(activity))
        }
    }

    fun attachOrUpdate(
        drawerContainer: ViewGroup,
        drawerNodes: List<UiNodeSnapshot>,
        settings: CompanionSettings,
        drawerVisible: Boolean,
    ) {
        if (!settings.enabled || !settings.quotaCardEnabled || !drawerVisible) {
            badgeContainer?.let { hideBadgeSilently(it) }
            return
        }

        val badge = ensureBadgeView(drawerContainer)
        renderBadge(settings)
        val positioned = calibrateAndPositionBesideSettings(badge, drawerContainer, drawerNodes)
        if (!positioned) {
            hideBadgeSilently(badge)
            return
        }
        revealBadgeCleanly(badge, drawerContainer)
    }

    fun syncPreDrawFrame(drawerContainer: ViewGroup, settings: CompanionSettings) {
        val badge = badgeContainer ?: return
        if (!settings.enabled || !settings.quotaCardEnabled || drawerContainer.visibility != View.VISIBLE) {
            hideBadgeSilently(badge)
            return
        }
        val ok = applyLockedGeometry(badge, drawerContainer)
        if (!ok) {
            hideBadgeSilently(badge)
        } else {
            revealBadgeCleanly(badge, drawerContainer)
        }
    }

    fun hide() {
        badgeContainer?.let { hideBadgeSilently(it) }
    }

    private fun hideBadgeSilently(badge: View) {
        if (badge.isClickable) badge.isClickable = false
        if (badge.importantForAccessibility != View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS) {
            badge.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        if (badge.visibility != View.INVISIBLE) {
            badge.visibility = View.INVISIBLE
        }
    }

    private fun revealBadgeCleanly(badge: View, drawerContainer: ViewGroup) {
        if (badge.alpha != 1f) badge.alpha = 1f
        if (!badge.isClickable) badge.isClickable = true
        if (badge.importantForAccessibility != View.IMPORTANT_FOR_ACCESSIBILITY_AUTO) {
            badge.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        }
        if (badge.visibility != View.VISIBLE) {
            badge.visibility = View.VISIBLE
        }
        if (drawerContainer.indexOfChild(badge) != drawerContainer.childCount - 1) {
            badge.bringToFront()
        }
    }

    private fun dp(v: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v, activity.resources.displayMetrics
    ).toInt()

    private fun dpF(v: Float): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v, activity.resources.displayMetrics
    )

    private fun isDarkTheme(drawerContainer: ViewGroup? = null): Boolean {
        val ctx = drawerContainer?.context ?: activity
        val mask = ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return mask == Configuration.UI_MODE_NIGHT_YES
    }

    private fun isImeVisible(drawerContainer: ViewGroup): Boolean {
        val drawerH = drawerContainer.height
        if (drawerH <= 0) return false
        val imeBottom = if (android.os.Build.VERSION.SDK_INT >= 30) {
            drawerContainer.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.ime())?.bottom ?: 0
        } else {
            @Suppress("DEPRECATION")
            val r = Rect()
            drawerContainer.getWindowVisibleDisplayFrame(r)
            if (r.height() > 0 && drawerH - r.height() > dp(120f)) drawerH - r.height() else 0
        }
        return imeBottom > dp(24f)
    }

    private fun badgeSizePx(): Int = dp(48f)

    private fun applyTranslation(badge: FrameLayout, targetLeft: Int, targetTop: Int) {
        val size = badgeSizePx()
        val lp = badge.layoutParams as? FrameLayout.LayoutParams
        if (lp == null || lp.width != size || lp.height != size || lp.gravity != (Gravity.TOP or Gravity.START) || lp.marginStart != 0 || lp.topMargin != 0) {
            badge.layoutParams = FrameLayout.LayoutParams(size, size, Gravity.TOP or Gravity.START)
        }
        val tx = targetLeft.toFloat()
        val ty = targetTop.toFloat()
        if (kotlin.math.abs(badge.translationX - tx) >= 0.5f) {
            badge.translationX = tx
        }
        if (kotlin.math.abs(badge.translationY - ty) >= 0.5f) {
            badge.translationY = ty
        }
    }

    private fun applyLockedGeometry(badge: FrameLayout, drawerContainer: ViewGroup): Boolean {
        val drawerW = drawerContainer.width
        val drawerH = drawerContainer.height
        if (drawerW <= 0 || drawerH <= 0) return false
        if (drawerContainer.visibility != View.VISIBLE) return false
        if (isImeVisible(drawerContainer)) return false
        if (lockedRelLeft < 0 || lockedRelTop < 0 || lockedDrawerWidth != drawerW || lockedDrawerHeight != drawerH) {
            return false
        }
        applyTranslation(badge, lockedRelLeft, lockedRelTop)
        return true
    }

    private fun calibrateAndPositionBesideSettings(
        badge: FrameLayout,
        drawerContainer: ViewGroup,
        drawerNodes: List<UiNodeSnapshot>,
    ): Boolean {
        val drawerW = drawerContainer.width
        val drawerH = drawerContainer.height
        if (drawerW <= 0 || drawerH <= 0) return false
        if (drawerContainer.visibility != View.VISIBLE) return false
        if (isImeVisible(drawerContainer)) return false

        val drawerLoc = IntArray(2)
        drawerContainer.getLocationOnScreen(drawerLoc)
        val drawerLeft = drawerLoc[0]
        val drawerTop = drawerLoc[1]
        val size = badgeSizePx()

        val settingsNode = drawerNodes
            .filter { n ->
                val isSettingsLabel = n.contentDesc.equals("Settings", ignoreCase = true) ||
                    n.contentDesc.equals("设置", ignoreCase = true) ||
                    n.text.equals("Settings", ignoreCase = true) ||
                    n.text.equals("设置", ignoreCase = true)
                if (!isSettingsLabel) return@filter false
                val relCy = n.bounds.centerY() - drawerTop
                val relCx = n.bounds.centerX() - drawerLeft
                relCy >= drawerH - dp(220f) &&
                    relCy < drawerH &&
                    relCx >= dp(12f) &&
                    relCx <= drawerW - dp(12f) &&
                    n.bounds.height() in dp(12f)..dp(96f)
            }
            .maxByOrNull { it.bounds.centerY() }

        if (settingsNode != null) {
            val relCx = settingsNode.bounds.centerX() - drawerLeft
            val relCy = settingsNode.bounds.centerY() - drawerTop
            val halfPill = dp(24f)
            val settingsPillRight = maxOf(settingsNode.bounds.right - drawerLeft, relCx + halfPill)
            val settingsPillLeft = minOf(settingsNode.bounds.left - drawerLeft, relCx - halfPill)
            val gap = dp(12f)
            val rightCandidate = settingsPillRight + gap
            val targetLeft = if (rightCandidate + size <= drawerW - dp(12f)) {
                rightCandidate
            } else {
                (settingsPillLeft - gap - size).coerceAtLeast(dp(12f))
            }
            val targetTop = (relCy - size / 2).coerceIn(0, (drawerH - size).coerceAtLeast(0))

            val isDrawerAtRest = kotlin.math.abs(drawerContainer.translationX) < 1f &&
                kotlin.math.abs(drawerContainer.scaleX - 1f) < 0.002f
            if (isDrawerAtRest) {
                lockedRelLeft = targetLeft
                lockedRelTop = targetTop
                lockedDrawerWidth = drawerW
                lockedDrawerHeight = drawerH
            }
            applyTranslation(badge, targetLeft, targetTop)
            return true
        }

        return applyLockedGeometry(badge, drawerContainer)
    }

    private fun stylePillBackground(pill: FrameLayout, dark: Boolean) {
        val fillColor = Color.parseColor(if (dark) "#282A2C" else "#FFFFFF")
        val strokeColor = Color.parseColor(if (dark) "#1FFFFFFF" else "#14000000")
        val rippleColor = Color.parseColor(if (dark) "#26F2F2F2" else "#181F1F1F")
        val shape = GradientDrawable().apply {
            this.shape = GradientDrawable.OVAL
            setColor(fillColor)
            setStroke(dp(0.75f).coerceAtLeast(1), strokeColor)
        }
        val mask = GradientDrawable().apply {
            this.shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
        }
        pill.background = RippleDrawable(ColorStateList.valueOf(rippleColor), shape, mask)
        pill.elevation = dpF(3f)
    }

    private fun ensureBadgeView(drawerContainer: ViewGroup): FrameLayout {
        badgeContainer?.let { existing ->
            if (existing.parent !== drawerContainer) {
                (existing.parent as? ViewGroup)?.removeView(existing)
                drawerContainer.addView(existing)
            }
            return existing
        }

        val dark = isDarkTheme(drawerContainer)
        val size = badgeSizePx()
        val pill = FrameLayout(activity).apply {
            visibility = View.INVISIBLE
            isClickable = true
            isFocusable = false
            isFocusableInTouchMode = false
            contentDescription = "Usage limits"
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setOval(0, 0, view.width, view.height)
                }
            }
            clipToOutline = true
            setOnClickListener { showQuotaBottomSheet() }
        }
        stylePillBackground(pill, dark)
        lastRenderedDark = dark

        val rings = DualRingQuotaView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        pill.addView(rings)
        pill.layoutParams = FrameLayout.LayoutParams(size, size, Gravity.TOP or Gravity.START)
        drawerContainer.addView(pill)

        badgeContainer = pill
        ringView = rings
        return pill
    }

    private fun severityColor(usedPct: Int, dark: Boolean, defaultHex: String): Int {
        return when {
            usedPct >= 85 -> Color.parseColor(if (dark) "#F28B82" else "#D93025")
            usedPct >= 60 -> Color.parseColor(if (dark) "#FDD663" else "#D97706")
            else -> Color.parseColor(defaultHex)
        }
    }

    private fun renderBadge(settings: CompanionSettings) {
        val pill = badgeContainer ?: return
        val rings = ringView ?: return
        val snap = latestQuota
        val dark = isDarkTheme(pill.parent as? ViewGroup)
        if (lastRenderedDark != dark) {
            stylePillBackground(pill, dark)
            lastRenderedDark = dark
        }

        val trackColor = Color.parseColor(if (dark) "#3C4043" else "#E6EAEF")
        val fiveHour = snap?.fiveHour
        val weekly = snap?.weekly
        val outerShown = fiveHour?.let { if (settings.showRemainingMode) it.remainingPct else it.usedPct }
        val innerShown = weekly?.let { if (settings.showRemainingMode) it.remainingPct else it.usedPct }
        val outerColor = severityColor(fiveHour?.usedPct ?: 0, dark, if (dark) "#8AB4F8" else "#1A73E8")
        val innerColor = severityColor(weekly?.usedPct ?: 0, dark, if (dark) "#C58AF9" else "#8430CE")

        rings.update(
            outerPct = outerShown,
            innerPct = innerShown,
            outerColor = outerColor,
            innerColor = innerColor,
            trackColor = trackColor,
        )
        pill.contentDescription = if (outerShown != null || innerShown != null) {
            val suffix = if (settings.showRemainingMode) "left" else "used"
            "Usage limits: 5h ${outerShown ?: "--"}% $suffix, 7d ${innerShown ?: "--"}% $suffix"
        } else {
            "Usage limits"
        }
    }

    private fun showQuotaBottomSheet() {
        NativeRobinHooks.triggerBackgroundQuotaRefresh(activity, force = false)
        val settings = CompanionBridge.loadSettings(activity)
        val snap = latestQuota ?: CompanionBridge.loadQuota(activity)?.takeUnless { isPollutedTier0(it) }
        latestQuota = snap

        val tierLabel = snap?.tier?.takeIf { it.isNotBlank() && !it.equals("TIER0", ignoreCase = true) }
            ?: NativeRobinHooks.footerTierLabel.takeIf { it.isNotBlank() }
        val subtitle = tierLabel?.let { "Plan · $it" } ?: "Syncing live quota in background…"

        GeminiSheetHelper.showBottomSheet(activity, "Usage limits", subtitle) { sheet, body, p ->
            fun addMetricCard(title: String, win: QuotaWindow?, isWeekly: Boolean, accentHex: String) {
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(16f), dp(14f), dp(16f), dp(14f))
                    background = GradientDrawable().apply {
                        setColor(p.surfaceContainer)
                        cornerRadius = dp(18f).toFloat()
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(10f) }
                }

                val topRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                topRow.addView(TextView(activity).apply {
                    text = title
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    typeface = Typeface.create("google-sans-medium", Typeface.NORMAL)
                    setTextColor(p.textPrimary)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                val pctStr = when {
                    win == null -> "--"
                    settings.showRemainingMode -> "${win.remainingPct}% left"
                    else -> "${win.usedPct}% used"
                }
                topRow.addView(TextView(activity).apply {
                    text = pctStr
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    typeface = Typeface.create("google-sans-medium", Typeface.NORMAL)
                    setTextColor(p.primary)
                })
                card.addView(topRow)

                val track = FrameLayout(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(6f),
                    ).apply {
                        topMargin = dp(10f)
                        bottomMargin = dp(8f)
                    }
                    background = GradientDrawable().apply {
                        setColor(p.outlineSubtle)
                        cornerRadius = dp(99f).toFloat()
                    }
                }
                val pct = if (win == null) 0 else if (settings.showRemainingMode) win.remainingPct else win.usedPct
                val barRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                }
                if (pct > 0) {
                    barRow.addView(View(activity).apply {
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, pct.toFloat())
                        background = GradientDrawable().apply {
                            setColor(severityColor(win?.usedPct ?: 0, p.dark, accentHex))
                            cornerRadius = dp(99f).toFloat()
                        }
                    })
                }
                if (pct < 100) {
                    barRow.addView(View(activity).apply {
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, (100 - pct).toFloat())
                    })
                }
                track.addView(barRow)
                card.addView(track)

                card.addView(TextView(activity).apply {
                    text = win?.formatReset(isWeekly = isWeekly) ?: "Tap Refresh below to fetch live values"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTextColor(p.textSecondary)
                })

                body.addView(card)
            }

            addMetricCard("5-hour limit", snap?.fiveHour, false, if (p.dark) "#8AB4F8" else "#1A73E8")
            addMetricCard("Weekly limit", snap?.weekly, true, if (p.dark) "#C58AF9" else "#8430CE")

            val toggleRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(4f); bottomMargin = dp(10f) }
            }
            val modeBtn = GeminiSheetHelper.makePillButton(
                activity,
                if (settings.showRemainingMode) "Mode: Left %" else "Mode: Used %",
                p,
                tonal = settings.showRemainingMode,
            ) {
                val next = settings.copy(showRemainingMode = !settings.showRemainingMode)
                CompanionBridge.saveSettings(activity, next)
                onSettingsChanged(next)
                renderBadge(next)
                sheet.dismiss()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8f)
                }
            }
            val levelLabel = when (settings.normalizedThinkingLevel) {
                CompanionSettings.LEVEL_HIGH -> "Auto: High"
                CompanionSettings.LEVEL_MEDIUM -> "Auto: Medium"
                else -> "Auto: OFF"
            }
            val autoHighBtn = GeminiSheetHelper.makePillButton(
                activity,
                levelLabel,
                p,
                tonal = settings.autoHighEnabled,
            ) {
                val next = settings.copy(autoThinkingLevel = settings.nextAutoThinkingLevel())
                CompanionBridge.saveSettings(activity, next)
                onSettingsChanged(next)
                sheet.dismiss()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            toggleRow.addView(modeBtn)
            toggleRow.addView(autoHighBtn)
            body.addView(toggleRow)

            val syncBtn = GeminiSheetHelper.makePillButton(
                activity,
                "Refresh quota now",
                p,
                primary = true,
            ) {
                sheet.dismiss()
                NativeRobinHooks.triggerBackgroundQuotaRefresh(activity, force = true)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }
            body.addView(syncBtn)
        }
    }
}
