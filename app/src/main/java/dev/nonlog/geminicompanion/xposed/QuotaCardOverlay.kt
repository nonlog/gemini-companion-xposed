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

    // Direct native AndroidView (SelectedAccountDisc host) reference inside Compose's AndroidViewsHandler.
    // Its local (top, bottom, right) inside drawerContainer updates at true 120fps on the exact same
    // layout pass as the footer — zero 100ms Compose AccessibilityNodeProvider lag, zero screen-coordinate drift.
    private var avatarHostRef: java.lang.ref.WeakReference<View>? = null
    private var lockedOffsetFromAvatarRight: Int = -1
    private var lockedForDrawerWidth: Int = -1
    private var cachedBadgeWidth: Int = 0
    private var cachedBadgeHeight: Int = 0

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
            badgeContainer?.let { hideBadgeSilently(it) }
            return
        }

        val badge = ensureBadgeView(drawerContainer)
        renderBadge(settings)
        val positioned = positionBadgeInStaticFooter(badge, drawerContainer, drawerNodes)
        if (!positioned) {
            hideBadgeSilently(badge)
            return
        }
        revealBadgeCleanly(badge, drawerContainer)
    }

    /**
     * True 120fps per-frame tracker invoked from decorView's OnPreDrawListener ONLY while the sidebar is open.
     * Anchors strictly to the live native Android `SelectedAccountDisc` host view (`avatarHost`) inside
     * Compose's `AndroidViewsHandler` using local layout coordinates — ZERO `AccessibilityNodeProvider`
     * polling and ZERO `View.GONE` transitions (which would trigger `requestLayout()` loops on DecorView).
     */
    fun syncPreDrawFrame(drawerContainer: ViewGroup, settings: CompanionSettings) {
        val badge = badgeContainer ?: return
        if (!settings.enabled || !settings.quotaCardEnabled || drawerContainer.visibility != View.VISIBLE) {
            hideBadgeSilently(badge)
            return
        }
        val ok = applyFooterGeometryFromAvatarHost(badge, drawerContainer)
        if (!ok) {
            hideBadgeSilently(badge)
        } else {
            revealBadgeCleanly(badge, drawerContainer)
        }
    }

    fun hide() {
        badgeContainer?.let { hideBadgeSilently(it) }
    }

    private fun hideBadgeSilently(badge: LinearLayout) {
        // CRITICAL: Always use View.INVISIBLE instead of View.GONE!
        // In Android View.setFlags(), toggling GONE <-> INVISIBLE calls requestLayout() up to DecorView,
        // firing OnGlobalLayoutListener in an infinite loop and disrupting Compose BasicTextField IME focus.
        if (badge.isClickable) badge.isClickable = false
        if (badge.importantForAccessibility != View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS) {
            badge.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        if (badge.visibility != View.INVISIBLE) {
            badge.visibility = View.INVISIBLE
        }
    }

    private fun revealBadgeCleanly(badge: LinearLayout, drawerContainer: ViewGroup) {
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

    /**
     * Locates the native Compose `AndroidViewHolder` wrapping `SelectedAccountDisc` (the user's
     * footer avatar circle) inside `drawerContainer`. Its `(top, bottom, right)` in `AndroidViewsHandler`
     * matches `drawerContainer`'s local coordinate space 1:1 and updates synchronously on every layout frame.
     */
    private fun isDescendantOf(child: View, ancestor: ViewGroup): Boolean {
        var cur = child.parent
        var guard = 0
        while (cur != null && guard < 12) {
            if (cur === ancestor) return true
            cur = cur.parent
            guard++
        }
        return false
    }

    private fun findAvatarHostView(drawerContainer: ViewGroup): View? {
        avatarHostRef?.get()?.let { cached ->
            if (cached.isAttachedToWindow && cached.isShown && isDescendantOf(cached, drawerContainer)) {
                return cached
            }
        }
        val queue = ArrayDeque<View>()
        queue.add(drawerContainer)
        while (queue.isNotEmpty()) {
            val v = queue.removeFirst()
            if (v === badgeContainer) continue
            val name = v.javaClass.name
            if (name.endsWith("SelectedAccountDisc") || name.contains("SelectedAccountDisc")) {
                val host = (v.parent as? View)?.takeIf { it !== drawerContainer } ?: v
                avatarHostRef = java.lang.ref.WeakReference(host)
                return host
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    queue.add(v.getChildAt(i))
                }
            }
        }
        return null
    }

    private fun computeAvatarLocalRect(avatarHost: View, drawerContainer: ViewGroup): Rect {
        var localLeft = avatarHost.left + avatarHost.translationX.toInt()
        var localTop = avatarHost.top + avatarHost.translationY.toInt()
        var p = avatarHost.parent as? View
        var guard = 0
        while (p != null && p !== drawerContainer && guard < 8) {
            localLeft += p.left + p.translationX.toInt()
            localTop += p.top + p.translationY.toInt()
            p = p.parent as? View
            guard++
        }
        return Rect(localLeft, localTop, localLeft + avatarHost.width, localTop + avatarHost.height)
    }

    private fun applyFooterGeometryFromAvatarHost(
        badge: LinearLayout,
        drawerContainer: ViewGroup,
    ): Boolean {
        val drawerH = drawerContainer.height
        val drawerW = drawerContainer.width
        if (drawerH <= 0 || drawerW <= 0) return false
        if (drawerContainer.visibility != View.VISIBLE) return false
        if (isImeVisible(drawerContainer)) return false

        val avatarHost = findAvatarHostView(drawerContainer) ?: return false
        if (avatarHost.visibility != View.VISIBLE || avatarHost.height < dp(24f)) return false

        val av = computeAvatarLocalRect(avatarHost, drawerContainer)
        // Only display when the footer is actually resting in the bottom zone (not lifted by an open IME)
        if (av.bottom < drawerH - dp(120f) || av.top < 0 || av.top >= drawerH || av.right < dp(24f)) return false

        ensureBadgeMeasured(badge, drawerW)
        val badgeW = cachedBadgeWidth
        val badgeH = cachedBadgeHeight

        val offsetX = if (lockedOffsetFromAvatarRight > 0) {
            lockedOffsetFromAvatarRight
        } else {
            val estProfileRight = av.right + dp(56f)
            val estSettingsLeft = drawerW - dp(52f)
            val estLeft = (estProfileRight + (estSettingsLeft - estProfileRight - badgeW) / 2)
                .coerceIn(dp(118f), (estSettingsLeft - badgeW - dp(8f)).coerceAtLeast(dp(118f)))
            (estLeft - av.right).coerceAtLeast(dp(56f))
        }
        // Anchor BOTH X and Y directly to the live native avatarHost so even if Compose slides
        // the inner sheet horizontally inside drawerContainer, badge tracks it 1:1 at 120fps!
        val targetLeft = av.right + offsetX
        if (targetLeft + badgeW > drawerW - dp(8f) || targetLeft < 0) return false
        val avatarCenterY = (av.top + av.bottom) / 2
        val targetTop = (avatarCenterY - badgeH / 2).coerceIn(0, (drawerH - badgeH).coerceAtLeast(0))

        val lp = badge.layoutParams as? FrameLayout.LayoutParams
        if (lp == null || lp.gravity != (Gravity.TOP or Gravity.START) || lp.marginStart != 0 || lp.topMargin != 0) {
            badge.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START,
            )
        }
        val tx = targetLeft.toFloat()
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
     * Calibrates the exact horizontal centering (`lockedRestLeft`) between `Adam/ULTRA` and `Settings`
     * strictly when `drawerContainer` is stationary at rest (`abs(translationX) < 1f`), then delegates
     * actual positioning to [applyFooterGeometryFromAvatarHost] (120fps native `SelectedAccountDisc` View).
     */
    private fun positionBadgeInStaticFooter(
        badge: LinearLayout,
        drawerContainer: ViewGroup,
        drawerNodes: List<UiNodeSnapshot>,
    ): Boolean {
        val drawerH = drawerContainer.height
        val drawerW = drawerContainer.width
        if (drawerH <= 0 || drawerW <= 0) return false
        if (drawerContainer.visibility != View.VISIBLE) return false
        if (isImeVisible(drawerContainer)) return false

        // Only calibrate horizontal centering ONCE per drawer width when drawerContainer is 100%
        // at rest AND unscaled (OverlappingDrawerLayout animates scaleX/scaleY ~0.92 -> 1.0 during
        // swipe open/close; calibrating while scaleX < 1.0 corrupts lockedOffsetFromAvatarRight with
        // scaled getBoundsInScreen() coords and causes a 16-22px horizontal snap 180ms after swipe!).
        val containerAtRest =
            kotlin.math.abs(drawerContainer.translationX) < 1f &&
            kotlin.math.abs(drawerContainer.translationY) < 1f &&
            kotlin.math.abs(drawerContainer.scaleX - 1f) < 0.002f &&
            kotlin.math.abs(drawerContainer.scaleY - 1f) < 0.002f
        val needsCalibration = lockedOffsetFromAvatarRight <= 0 || lockedForDrawerWidth != drawerW

        if (containerAtRest && needsCalibration) {
            val containerLoc = IntArray(2)
            drawerContainer.getLocationOnScreen(containerLoc)
            val drawerLeft = containerLoc[0]
            val drawerTop = containerLoc[1]
            if (kotlin.math.abs(drawerLeft) <= 2) {
                val footerZoneTop = drawerTop + drawerH - dp(108f)

                val settingsNode = drawerNodes.lastOrNull {
                    it.bounds.top >= footerZoneTop &&
                        it.bounds.right > drawerLeft + dp(180f) &&
                        (it.contentDesc.equals("Settings", ignoreCase = true) ||
                            it.text.equals("Settings", ignoreCase = true) ||
                            it.contentDesc.contains("设置"))
                }
                if (settingsNode != null) {
                    ensureBadgeMeasured(badge, drawerW)
                    val badgeW = cachedBadgeWidth
                    val gearCenterY = settingsNode.bounds.centerY()
                    val settingsLeft = settingsNode.bounds.left
                    val settingsRight = settingsNode.bounds.right

                    val acctName = NativeRobinHooks.footerAccountName
                    val tierLbl = NativeRobinHooks.footerTierLabel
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
                    val minProfileLeft = profileNodes.minOfOrNull { it.bounds.left } ?: -1
                    if (profileNodes.isNotEmpty() &&
                        minProfileLeft >= drawerLeft + dp(54f) &&
                        (settingsRight - drawerLeft) >= (drawerW * 0.88f).toInt()
                    ) {
                        val profileRight = profileNodes.maxOf { it.bounds.right }
                        val relProfileRight = profileRight - drawerLeft
                        val relSettingsLeft = settingsLeft - drawerLeft
                        val centeredLeft = relProfileRight + (relSettingsLeft - relProfileRight - badgeW) / 2
                        val minLeft = (relProfileRight + dp(8f)).coerceAtLeast(dp(108f))
                        val maxLeft = (relSettingsLeft - badgeW - dp(8f)).coerceAtLeast(minLeft)
                        val calibratedLeft = centeredLeft.coerceIn(minLeft, maxLeft)
                        findAvatarHostView(drawerContainer)?.let { avHost ->
                            val av = computeAvatarLocalRect(avHost, drawerContainer)
                            if (av.right > dp(24f) && calibratedLeft > av.right) {
                                lockedOffsetFromAvatarRight = calibratedLeft - av.right
                                lockedForDrawerWidth = drawerW
                            }
                        }
                    }
                }
            }
        }

        return applyFooterGeometryFromAvatarHost(badge, drawerContainer)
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
            isFocusable = false
            isFocusableInTouchMode = false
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
