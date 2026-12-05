package dev.nonlog.geminicompanion.xposed

import android.app.Activity
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeProvider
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
    private var badgeContainer: LinearLayout? = null
    private var row5hLbl: TextView? = null
    private var row5hTrack: FrameLayout? = null
    private var row5hBar: View? = null
    private var row5hVal: TextView? = null
    private var rowWkLbl: TextView? = null
    private var rowWkTrack: FrameLayout? = null
    private var rowWkBar: View? = null
    private var rowWkVal: TextView? = null
    private var latestQuota: QuotaSnapshot? = null
    private var lastDrawerNodes: List<UiNodeSnapshot> = emptyList()

    // Direct Compose AccessibilityNodeProvider handle for 120fps slide-locked & inset-live footer tracking
    private var settingsProvider: AccessibilityNodeProvider? = null
    private var settingsVirtualId: Int = AccessibilityNodeProvider.HOST_VIEW_ID
    private var lockedOffsetFromSettingsRight: Int = -1
    private var lockedRestSettingsRight: Int = -1
    private var lockedRestLeft: Int = -1
    private var cachedBadgeWidth: Int = 0
    private var cachedBadgeHeight: Int = 0
    private var cachedContentPaneRef: java.lang.ref.WeakReference<View>? = null
    private var lastSettledBounds = Rect()
    private var lastSettledContentX: Float = Float.NaN
    private var settledFrameCount: Int = 0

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
        lastDrawerNodes = drawerNodes
        if (!settings.enabled || !settings.quotaCardEnabled || !drawerVisible) {
            badgeContainer?.visibility = View.GONE
            return
        }

        val badge = ensureBadgeView(drawerContainer)
        renderBadge(settings)
        val positioned = positionBadgeInStaticFooter(badge, drawerContainer, drawerNodes)
        if (!positioned) {
            hideBadgeSilently(badge, gone = false)
            return
        }
        revealBadgeCleanly(badge)
    }

    /**
     * Ultra-lightweight (<0.04ms) per-frame tracker invoked from decorView's OnPreDrawListener
     * while the sidebar is open. Verifies Settings node identity, checks the real main content
     * pane (`assistant_robin_side_nav_host_content_container`) position directly (immune to
     * obfuscated DrawerLayout class names), positions via hardware translationX/translationY
     * (zero setLayoutParams inside onPreDraw), and requires 2 consecutive settled frames before
     * revealing so opening a conversation + swiping the sidebar never drifts or jumps.
     */
    fun syncPreDrawFrame(drawerContainer: ViewGroup, settings: CompanionSettings) {
        val badge = badgeContainer ?: return
        if (!settings.enabled || !settings.quotaCardEnabled) {
            hideBadgeSilently(badge, gone = true)
            return
        }
        val provider = settingsProvider ?: return
        if (settingsVirtualId == AccessibilityNodeProvider.HOST_VIEW_ID) return
        if (isImeVisible(drawerContainer)) {
            hideBadgeSilently(badge, gone = false)
            return
        }
        val info = runCatching { provider.createAccessibilityNodeInfo(settingsVirtualId) }.getOrNull() ?: run {
            hideBadgeSilently(badge, gone = false)
            return
        }
        // Guard against Compose recycling virtualNodeId after opening a conversation
        val cd = info.contentDescription?.toString().orEmpty()
        val txt = info.text?.toString().orEmpty()
        val isStillSettings = cd.equals("Settings", ignoreCase = true) ||
            txt.equals("Settings", ignoreCase = true) ||
            cd.contains("设置") ||
            txt.contains("设置")
        if (!isStillSettings) {
            settingsVirtualId = AccessibilityNodeProvider.HOST_VIEW_ID
            hideBadgeSilently(badge, gone = false)
            return
        }

        val r = Rect()
        runCatching { info.getBoundsInScreen(r) }
        val ok = applyFooterGeometryFromSettingsBounds(badge, drawerContainer, r, requireSettled = true)
        if (!ok) {
            hideBadgeSilently(badge, gone = false, resetSettled = false)
        } else {
            revealBadgeCleanly(badge)
        }
    }

    fun hide() {
        settledFrameCount = 0
        lastSettledBounds.setEmpty()
        lastSettledContentX = Float.NaN
        badgeContainer?.let { hideBadgeSilently(it, gone = true) }
    }

    private fun hideBadgeSilently(badge: LinearLayout, gone: Boolean, resetSettled: Boolean = true) {
        if (resetSettled) {
            settledFrameCount = 0
        }
        val targetVis = if (gone) View.GONE else View.INVISIBLE
        if (badge.visibility != targetVis) {
            badge.visibility = targetVis
        }
    }

    private fun revealBadgeCleanly(badge: LinearLayout) {
        if (badge.alpha != 1f) badge.alpha = 1f
        if (badge.visibility != View.VISIBLE) {
            badge.visibility = View.VISIBLE
            badge.bringToFront()
        }
    }

    private fun dp(v: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v, activity.resources.displayMetrics
    ).toInt()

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

    private fun ensureBadgeMeasured(badge: LinearLayout, drawerW: Int) {
        if (cachedBadgeWidth <= 0 || cachedBadgeHeight <= 0 || badge.width <= 0) {
            badge.measure(
                View.MeasureSpec.makeMeasureSpec(drawerW, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            cachedBadgeWidth = badge.measuredWidth.coerceAtLeast(dp(102f))
            cachedBadgeHeight = badge.measuredHeight.coerceAtLeast(dp(24f))
        }
    }

    private fun findMainContentPane(drawerContainer: ViewGroup): View? {
        cachedContentPaneRef?.get()?.let { cached ->
            if (cached.isAttachedToWindow) return cached
        }
        val decor = activity.window?.decorView
        val found = if (decor != null) {
            UiNodeInspector.findViewByResourceName(decor, "assistant_robin_side_nav_host_content_container")
        } else {
            null
        }
        if (found != null) {
            cachedContentPaneRef = java.lang.ref.WeakReference(found)
            return found
        }
        // Fallback: largest visible sibling under the overlapping drawer host
        val parent = drawerContainer.parent as? ViewGroup ?: return null
        for (i in 0 until parent.childCount) {
            val sibling = parent.getChildAt(i)
            if (sibling !== drawerContainer && sibling.visibility == View.VISIBLE && sibling.width >= drawerContainer.width / 2) {
                cachedContentPaneRef = java.lang.ref.WeakReference(sibling)
                return sibling
            }
        }
        return null
    }

    private fun isDrawerOverlappedByMainPane(
        drawerContainer: ViewGroup,
        drawerW: Int,
        minClearX: Float = drawerW * 0.82f,
    ): Boolean {
        val contentPane = findMainContentPane(drawerContainer) ?: return false
        if (contentPane.visibility != View.VISIBLE || contentPane.width < drawerW / 2) return false
        // In Gemini's OverlappingDrawerLayout, the open drawer leaves a sliver of contentPane at the right edge
        // (~88-96% of screen width). Only treat as overlapped when contentPane covers the Settings/quota zone.
        return contentPane.x < minClearX
    }

    private fun applyFooterGeometryFromSettingsBounds(
        badge: LinearLayout,
        drawerContainer: ViewGroup,
        settingsBounds: Rect,
        requireSettled: Boolean = false,
    ): Boolean {
        val drawerH = drawerContainer.height
        val drawerW = drawerContainer.width
        if (drawerH <= 0 || drawerW <= 0) return false
        val containerLoc = IntArray(2)
        drawerContainer.getLocationOnScreen(containerLoc)
        val drawerLeft = containerLoc[0]
        val drawerTop = containerLoc[1]

        // Hide immediately if Settings gear is clipped or slid off-screen during a swipe gesture
        if (settingsBounds.width() < dp(20f) || settingsBounds.height() < dp(20f)) {
            settledFrameCount = 0
            return false
        }
        val relSettingsRight = settingsBounds.right - drawerLeft
        if (relSettingsRight < (drawerW * 0.85f).toInt()) {
            settledFrameCount = 0
            return false
        }

        val footerZoneTop = drawerTop + drawerH - dp(108f)
        if (settingsBounds.top < footerZoneTop) {
            settledFrameCount = 0
            return false
        }

        val drawerOriginKey = drawerLeft.toFloat() * 10000f + drawerTop.toFloat()
        val boundsStable = !lastSettledBounds.isEmpty &&
            kotlin.math.abs(settingsBounds.left - lastSettledBounds.left) <= 1 &&
            kotlin.math.abs(settingsBounds.top - lastSettledBounds.top) <= 1 &&
            kotlin.math.abs(settingsBounds.right - lastSettledBounds.right) <= 1 &&
            kotlin.math.abs(settingsBounds.bottom - lastSettledBounds.bottom) <= 1 &&
            !lastSettledContentX.isNaN() &&
            kotlin.math.abs(drawerOriginKey - lastSettledContentX) <= 1f

        if (boundsStable) {
            settledFrameCount = (settledFrameCount + 1).coerceAtMost(10)
        } else {
            lastSettledBounds.set(settingsBounds)
            lastSettledContentX = drawerOriginKey
            settledFrameCount = 1
        }
        if (requireSettled && settledFrameCount < 2) {
            // Schedule exactly one next-vsync tick so OnPreDrawListener runs again once stationary
            badge.postOnAnimation { drawerContainer.invalidate() }
            return false
        }

        ensureBadgeMeasured(badge, drawerW)
        val badgeH = cachedBadgeHeight

        if (lockedOffsetFromSettingsRight <= 0) return false
        lockedRestSettingsRight = relSettingsRight
        lockedRestLeft = (relSettingsRight - lockedOffsetFromSettingsRight)
            .coerceIn(dp(108f), (settingsBounds.left - drawerLeft - cachedBadgeWidth - dp(6f)).coerceAtLeast(dp(108f)))

        val minFooterTop = (settingsBounds.top - drawerTop - dp(1f)).coerceAtLeast(0)
        val maxFooterTop = (drawerH - badgeH).coerceAtLeast(minFooterTop)
        val targetTop = (settingsBounds.centerY() - drawerTop - badgeH / 2).coerceIn(minFooterTop, maxFooterTop)

        // Anchor at (0, 0) once and position strictly via hardware translationX/translationY:
        // zero requestLayout() inside OnPreDrawListener and zero 1-frame layout snap/drift.
        val lp = badge.layoutParams as? FrameLayout.LayoutParams
        if (lp == null || lp.gravity != (Gravity.TOP or Gravity.START) || lp.marginStart != 0 || lp.topMargin != 0) {
            badge.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START,
            )
        }
        val tx = lockedRestLeft.toFloat()
        val ty = targetTop.toFloat()
        if (kotlin.math.abs(badge.translationX - tx) >= 0.5f) {
            badge.translationX = tx
        }
        if (kotlin.math.abs(badge.translationY - ty) >= 0.5f) {
            badge.translationY = ty
        }
        return true
    }

    /**
     * Anchors the transparent, borderless 5h/7d bar strictly to the `Settings` gear's exact vertical
     * center and horizontally centered between `Adam/ULTRA` and `Settings` inside Gemini's static footer (`ckur`).
     * Locks the invariant distance `(settingsRight - centeredLeft)` only when both `Adam/ULTRA` and `Settings`
     * are unclipped inside the drawer, eliminating all post-conversation or mid-slide drift.
     */
    private fun positionBadgeInStaticFooter(
        badge: LinearLayout,
        drawerContainer: ViewGroup,
        drawerNodes: List<UiNodeSnapshot>,
    ): Boolean {
        val drawerH = drawerContainer.height
        val drawerW = drawerContainer.width
        if (drawerH <= 0 || drawerW <= 0) return false
        if (isImeVisible(drawerContainer)) return false

        val acctName = NativeRobinHooks.footerAccountName
        val tierLbl = NativeRobinHooks.footerTierLabel

        val containerLoc = IntArray(2)
        drawerContainer.getLocationOnScreen(containerLoc)
        val drawerLeft = containerLoc[0]
        val drawerTop = containerLoc[1]

        val footerZoneTop = drawerTop + drawerH - dp(108f)
        val settingsNode = drawerNodes.lastOrNull {
            it.bounds.top >= footerZoneTop &&
                it.bounds.right > drawerLeft + dp(180f) &&
                (it.contentDesc.equals("Settings", ignoreCase = true) ||
                    it.text.equals("Settings", ignoreCase = true) ||
                    it.contentDesc.contains("设置"))
        } ?: return false

        if (settingsNode.a11yProvider != null && settingsNode.virtualNodeId != AccessibilityNodeProvider.HOST_VIEW_ID) {
            settingsProvider = settingsNode.a11yProvider
            settingsVirtualId = settingsNode.virtualNodeId
        }

        ensureBadgeMeasured(badge, drawerW)
        val badgeW = cachedBadgeWidth

        val gearCenterY = settingsNode.bounds.centerY()
        val settingsLeft = settingsNode.bounds.left
        val settingsRight = settingsNode.bounds.right

        val knownProfileLabels = buildSet {
            if (acctName.isNotBlank()) add(acctName.lowercase())
            if (tierLbl.isNotBlank()) add(tierLbl.lowercase())
            add("ultra")
            add("advanced")
            add("pro")
            add("plus")
        }

        val profileNodes = drawerNodes.filter { n ->
            val txt = n.text.trim()
            txt.isNotEmpty() &&
                knownProfileLabels.contains(txt.lowercase()) &&
                kotlin.math.abs(n.bounds.centerY() - gearCenterY) <= dp(24f) &&
                n.bounds.right < settingsLeft - dp(80f)
        }

        // Only update horizontal centering offset when profile labels are completely unclipped at left edge
        val minProfileLeft = profileNodes.minOfOrNull { it.bounds.left } ?: -1
        if (profileNodes.isNotEmpty() && minProfileLeft >= drawerLeft + dp(44f)) {
            val profileRight = profileNodes.maxOf { it.bounds.right }
            val relProfileRight = profileRight - drawerLeft
            val relSettingsLeft = settingsLeft - drawerLeft
            val relSettingsRight = settingsRight - drawerLeft
            val centeredLeft = relProfileRight + (relSettingsLeft - relProfileRight - badgeW) / 2
            val minLeft = (relProfileRight + dp(8f)).coerceAtLeast(dp(108f))
            val maxLeft = (relSettingsLeft - badgeW - dp(8f)).coerceAtLeast(minLeft)
            val targetLeft = centeredLeft.coerceIn(minLeft, maxLeft)

            lockedOffsetFromSettingsRight = relSettingsRight - targetLeft
            if (minProfileLeft >= drawerLeft + dp(54f) && relSettingsRight >= (drawerW * 0.72f).toInt()) {
                lockedRestSettingsRight = relSettingsRight
                lockedRestLeft = targetLeft
            }
        }

        return applyFooterGeometryFromSettingsBounds(badge, drawerContainer, settingsNode.bounds)
    }

    private fun ensureBadgeView(drawerContainer: ViewGroup): LinearLayout {
        badgeContainer?.let { existing ->
            if (existing.parent !== drawerContainer) {
                (existing.parent as? ViewGroup)?.removeView(existing)
                drawerContainer.addView(existing)
            }
            return existing
        }

        val dark = isDarkTheme(drawerContainer)
        val textColor = if (dark) Color.parseColor("#C4C7C5") else Color.parseColor("#444746")
        val trackColor = if (dark) Color.parseColor("#333537") else Color.parseColor("#DDE3EA")
        val rippleColor = Color.parseColor(if (dark) "#1FF2F2F2" else "#141F1F1F")

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4f), dp(1f), dp(4f), dp(1f))
            // Completely borderless / backgroundless at rest (subtle rounded ripple only when tapped)
            val mask = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(8f).toFloat()
            }
            background = RippleDrawable(ColorStateList.valueOf(rippleColor), null, mask)
            elevation = 0f
            isClickable = true
            isFocusable = true
            setOnClickListener { showQuotaBottomSheet() }
        }

        fun buildRow(prefix: String, accentHex: String, topMarginDp: Float = 0f): Array<View> {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    if (topMarginDp > 0f) topMargin = dp(topMarginDp)
                }
            }
            val lbl = TextView(activity).apply {
                text = prefix
                includeFontPadding = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                setTextColor(textColor)
                layoutParams = LinearLayout.LayoutParams(dp(18f), ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val track = FrameLayout(activity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(48f), dp(3.5f)).apply {
                    marginStart = dp(4f)
                    marginEnd = dp(5f)
                }
                background = GradientDrawable().apply {
                    setColor(trackColor)
                    cornerRadius = dp(99f).toFloat()
                }
            }
            val fill = View(activity).apply {
                layoutParams = FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT)
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(accentHex))
                    cornerRadius = dp(99f).toFloat()
                }
            }
            track.addView(fill)

            val pctTv = TextView(activity).apply {
                text = "--%"
                includeFontPadding = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                setTextColor(textColor)
                typeface = Typeface.create("google-sans-medium", Typeface.NORMAL)
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(dp(30f), ViewGroup.LayoutParams.WRAP_CONTENT)
            }

            row.addView(lbl)
            row.addView(track)
            row.addView(pctTv)
            return arrayOf(row, lbl, track, fill, pctTv)
        }

        val r5 = buildRow("5h", if (dark) "#A8C7FA" else "#0B57D0", topMarginDp = 0f)
        val rW = buildRow("7d", if (dark) "#7CACF8" else "#1A73E8", topMarginDp = 3.5f)

        card.addView(r5[0])
        card.addView(rW[0])

        card.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START,
        )
        drawerContainer.addView(card)

        badgeContainer = card
        row5hLbl = r5[1] as TextView
        row5hTrack = r5[2] as FrameLayout
        row5hBar = r5[3]
        row5hVal = r5[4] as TextView
        rowWkLbl = rW[1] as TextView
        rowWkTrack = rW[2] as FrameLayout
        rowWkBar = rW[3]
        rowWkVal = rW[4] as TextView
        return card
    }

    private fun severityColor(usedPct: Int, dark: Boolean, defaultHex: String): Int {
        return when {
            usedPct >= 85 -> Color.parseColor(if (dark) "#F28B82" else "#B3261E")
            usedPct >= 60 -> Color.parseColor(if (dark) "#FDD663" else "#D97706")
            else -> Color.parseColor(defaultHex)
        }
    }

    private fun renderBadge(settings: CompanionSettings) {
        val snap = latestQuota
        val dark = isDarkTheme(badgeContainer?.parent as? ViewGroup)
        val textColor = if (dark) Color.parseColor("#C4C7C5") else Color.parseColor("#444746")
        val trackColor = if (dark) Color.parseColor("#333537") else Color.parseColor("#DDE3EA")
        row5hLbl?.setTextColor(textColor)
        rowWkLbl?.setTextColor(textColor)
        row5hVal?.setTextColor(textColor)
        rowWkVal?.setTextColor(textColor)
        (row5hTrack?.background as? GradientDrawable)?.setColor(trackColor)
        (rowWkTrack?.background as? GradientDrawable)?.setColor(trackColor)
        val trackWidthPx = dp(48f)

        fun updateRow(win: QuotaWindow?, fill: View?, tv: TextView?, defaultHex: String) {
            if (fill == null || tv == null) return
            if (win == null) {
                if (tv.text?.toString() != "--%") tv.text = "--%"
                if (fill.layoutParams.width != 0) {
                    fill.layoutParams = fill.layoutParams.apply { width = 0 }
                }
                return
            }
            val shown = if (settings.showRemainingMode) win.remainingPct else win.usedPct
            val nextText = "$shown%"
            if (tv.text?.toString() != nextText) {
                tv.text = nextText
            }
            val nextWidth = (trackWidthPx * (shown / 100f)).toInt().coerceAtLeast(if (shown > 0) dp(2f) else 0)
            if (fill.layoutParams.width != nextWidth) {
                fill.layoutParams = fill.layoutParams.apply { width = nextWidth }
            }
            (fill.background as? GradientDrawable)?.setColor(severityColor(win.usedPct, dark, defaultHex))
        }

        updateRow(snap?.fiveHour, row5hBar, row5hVal, if (dark) "#A8C7FA" else "#0B57D0")
        updateRow(snap?.weekly, rowWkBar, rowWkVal, if (dark) "#7CACF8" else "#1A73E8")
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

            addMetricCard("5-hour limit", snap?.fiveHour, false, if (p.dark) "#A8C7FA" else "#0B57D0")
            addMetricCard("Weekly limit", snap?.weekly, true, if (p.dark) "#7CACF8" else "#1A73E8")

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
