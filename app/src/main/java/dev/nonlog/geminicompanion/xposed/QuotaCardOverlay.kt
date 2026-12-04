package dev.nonlog.geminicompanion.xposed

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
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
    private var row5hBar: View? = null
    private var row5hVal: TextView? = null
    private var rowWkBar: View? = null
    private var rowWkVal: TextView? = null
    private var latestQuota: QuotaSnapshot? = null
    private var lastDrawerNodes: List<UiNodeSnapshot> = emptyList()

    // Locked footer anchor coordinates per (drawerW, drawerH, accountName, tierLabel)
    // Guarantees 0.0px vertical/horizontal jitter when scrolling sidebar conversations!
    private var lockedGeomKey: String = ""
    private var lockedMarginStart: Int = -1
    private var lockedTopMargin: Int = -1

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
        // Prefer exact ViewModel timestamp if already captured for the same percentage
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
            android.util.Log.i(
                "GeminiCompanion",
                "Captured native UI quota: tier=${parsed.tier} 5h=${parsed.fiveHour?.usedPct}% 7d=${parsed.weekly?.usedPct}%",
            )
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
        positionBadgeInStaticFooter(badge, drawerContainer, drawerNodes)
        if (badge.visibility != View.VISIBLE) {
            badge.visibility = View.VISIBLE
            badge.bringToFront()
        }
        renderBadge(settings)
    }

    fun hide() {
        badgeContainer?.visibility = View.GONE
    }

    private fun dp(v: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v, activity.resources.displayMetrics
    ).toInt()

    private fun isDarkTheme(drawerContainer: ViewGroup? = null): Boolean {
        val ctx = drawerContainer?.context ?: activity
        val mask = ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return mask == Configuration.UI_MODE_NIGHT_YES
    }

    /**
     * Anchors the borderless 5h/7d bar strictly to the static footer (`ckur`: profile name/tier + Settings gear).
     * Never matches scrolling LazyColumn conversation titles, and locks `(marginStart, topMargin)` once per
     * drawer geometry so scrolling the sidebar causes literally 0px movement.
     */
    private fun positionBadgeInStaticFooter(
        badge: LinearLayout,
        drawerContainer: ViewGroup,
        drawerNodes: List<UiNodeSnapshot>,
    ) {
        val drawerH = drawerContainer.height
        val drawerW = drawerContainer.width
        if (drawerH <= 0 || drawerW <= 0) return

        val acctName = NativeRobinHooks.footerAccountName
        val tierLbl = NativeRobinHooks.footerTierLabel
        val geomKey = "$drawerW:$drawerH:$acctName:$tierLbl"

        if (geomKey == lockedGeomKey && lockedMarginStart >= 0 && lockedTopMargin >= 0) {
            val lp = badge.layoutParams as? FrameLayout.LayoutParams
            if (lp != null && lp.marginStart == lockedMarginStart && lp.topMargin == lockedTopMargin) {
                return
            }
        }

        val containerLoc = IntArray(2)
        drawerContainer.getLocationOnScreen(containerLoc)
        val drawerLeft = containerLoc[0]
        val drawerTop = containerLoc[1]
        // Only inspect while drawer isn't mid-slide offscreen
        val slidesettled = kotlin.math.abs(drawerLeft) <= dp(8f)

        // Google SideNav LazyColumn overlaps the top of drawerH - 136dp!
        // Match ONLY the static bottom profile footer Row (`Settings` + `Adam`/`ULTRA`), which sits in the bottom 88dp.
        val footerZoneTop = drawerTop + drawerH - dp(92f)
        val settingsNode = drawerNodes.lastOrNull {
            it.bounds.top >= footerZoneTop && (
                it.contentDesc.equals("Settings", ignoreCase = true) ||
                    it.text.equals("Settings", ignoreCase = true) ||
                    it.contentDesc.contains("设置")
                )
        }

        val knownProfileLabels = buildSet {
            if (acctName.isNotBlank()) add(acctName.lowercase())
            if (tierLbl.isNotBlank()) add(tierLbl.lowercase())
            add("ultra")
            add("advanced")
            add("pro")
            add("plus")
        }

        val settingsLeft = settingsNode?.bounds?.left ?: (drawerLeft + drawerW - dp(68f))
        val bandTop = settingsNode?.bounds?.top?.minus(dp(12f)) ?: footerZoneTop
        val bandBottom = settingsNode?.bounds?.bottom?.plus(dp(14f)) ?: (drawerTop + drawerH)

        // Match ONLY static footer profile labels ("Adam", "ULTRA") in the same vertical footer row
        val profileNodes = drawerNodes.filter { n ->
            val txt = n.text.trim()
            txt.isNotEmpty() &&
                n.bounds.top >= bandTop &&
                n.bounds.bottom <= bandBottom &&
                n.bounds.right < settingsLeft - dp(24f) &&
                (knownProfileLabels.contains(txt.lowercase()) || (txt.length <= 16 && n.bounds.left in (drawerLeft + dp(76f))..(drawerLeft + dp(148f))))
        }

        val profileRight = profileNodes.maxOfOrNull { it.bounds.right }
            ?: (drawerLeft + dp(142f))

        val profileCenterY = if (profileNodes.isNotEmpty()) {
            (profileNodes.minOf { it.bounds.top } + profileNodes.maxOf { it.bounds.bottom }) / 2
        } else {
            null
        }

        val centerYScreen = when {
            settingsNode != null && profileCenterY != null -> (settingsNode.bounds.centerY() + profileCenterY) / 2
            settingsNode != null -> settingsNode.bounds.centerY()
            profileCenterY != null -> profileCenterY
            else -> drawerTop + drawerH - dp(46f)
        }

        badge.measure(
            View.MeasureSpec.makeMeasureSpec(drawerW, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val badgeW = badge.measuredWidth.coerceAtLeast(dp(106f))
        val badgeH = badge.measuredHeight.coerceAtLeast(dp(30f))

        val gapLeft = (profileRight - drawerLeft) + dp(10f)
        val gapRight = (settingsLeft - drawerLeft) - dp(10f)
        val availableGap = (gapRight - gapLeft).coerceAtLeast(badgeW)
        val targetLeft = (gapLeft + (availableGap - badgeW) / 2)
            .coerceIn(dp(132f), (drawerW - badgeW - dp(60f)).coerceAtLeast(dp(132f)))
        val minTop = (drawerH - dp(84f)).coerceAtLeast(0)
        val maxTop = (drawerH - badgeH - dp(12f)).coerceAtLeast(minTop)
        val targetTop = (centerYScreen - drawerTop - badgeH / 2)
            .coerceIn(minTop, maxTop)

        if (slideSettled(slidesettled, settingsNode != null)) {
            if (lockedGeomKey != geomKey || lockedTopMargin != targetTop) {
                android.util.Log.i(
                    "GeminiCompanion",
                    "Locked quota bar: left=$targetLeft top=$targetTop badgeH=$badgeH gearCy=${settingsNode?.bounds?.centerY()} profCy=$profileCenterY drawerTop=$drawerTop drawerH=$drawerH",
                )
            }
            lockedGeomKey = geomKey
            lockedMarginStart = targetLeft
            lockedTopMargin = targetTop
        }

        val finalLeft = if (lockedMarginStart >= 0 && geomKey == lockedGeomKey) lockedMarginStart else targetLeft
        val finalTop = if (lockedTopMargin >= 0 && geomKey == lockedGeomKey) lockedTopMargin else targetTop

        val lp = (badge.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START,
            )
        if (lp.gravity != (Gravity.TOP or Gravity.START) ||
            lp.marginStart != finalLeft ||
            lp.topMargin != finalTop
        ) {
            lp.gravity = Gravity.TOP or Gravity.START
            lp.marginStart = finalLeft
            lp.topMargin = finalTop
            lp.bottomMargin = 0
            badge.layoutParams = lp
        }
    }

    private fun slideSettled(drawerAtRest: Boolean, hasSettingsNode: Boolean): Boolean {
        return drawerAtRest && hasSettingsNode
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
        val surfaceTint = if (dark) Color.parseColor("#131314") else Color.parseColor("#F8FAFD")
        val textColor = if (dark) Color.parseColor("#C4C7C5") else Color.parseColor("#444746")
        val trackColor = if (dark) Color.parseColor("#333537") else Color.parseColor("#DDE3EA")

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6f), dp(3f), dp(6f), dp(3f))
            // Solid footer-matching surface prevents scrolled LazyColumn text from bleeding through behind 5h/7d!
            background = GradientDrawable().apply {
                setColor(surfaceTint)
                cornerRadius = dp(8f).toFloat()
            }
            elevation = 0f
            isClickable = true
            isFocusable = true
            setOnClickListener { showQuotaBottomSheet() }
        }

        fun buildRow(prefix: String, accentHex: String, topMarginDp: Float = 0f): Triple<LinearLayout, View, TextView> {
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
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                setTextColor(textColor)
                typeface = Typeface.create("google-sans-medium", Typeface.NORMAL)
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(dp(30f), ViewGroup.LayoutParams.WRAP_CONTENT)
            }

            row.addView(lbl)
            row.addView(track)
            row.addView(pctTv)
            return Triple(row, fill, pctTv)
        }

        val (r5h, fill5h, val5h) = buildRow("5h", if (dark) "#A8C7FA" else "#0B57D0", topMarginDp = 0f)
        val (rWk, fillWk, valWk) = buildRow("7d", if (dark) "#7CACF8" else "#1A73E8", topMarginDp = 4f)

        card.addView(r5h)
        card.addView(rWk)

        card.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START,
        )
        drawerContainer.addView(card)

        badgeContainer = card
        row5hBar = fill5h
        row5hVal = val5h
        rowWkBar = fillWk
        rowWkVal = valWk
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
        val surfaceTint = if (dark) Color.parseColor("#131314") else Color.parseColor("#F8FAFD")
        val textColor = if (dark) Color.parseColor("#C4C7C5") else Color.parseColor("#444746")
        (badgeContainer?.background as? GradientDrawable)?.setColor(surfaceTint)
        row5hVal?.setTextColor(textColor)
        rowWkVal?.setTextColor(textColor)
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
        val settings = CompanionBridge.loadSettings(activity)
        val snap = latestQuota ?: CompanionBridge.loadQuota(activity)?.takeUnless { isPollutedTier0(it) }
        latestQuota = snap

        val tierLabel = snap?.tier?.takeIf { it.isNotBlank() && !it.equals("TIER0", ignoreCase = true) }
            ?: NativeRobinHooks.footerTierLabel.takeIf { it.isNotBlank() }
        val subtitle = tierLabel?.let { "Plan · $it" } ?: "Open Settings → Usage limits to sync live values"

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
                    text = win?.formatReset(isWeekly = isWeekly) ?: "Tap below to open Usage limits once and sync"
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
                val triggered = NativeRobinHooks.triggerBackgroundQuotaRefresh(activity, force = true)
                if (!triggered) {
                    val settingsNode = lastDrawerNodes.firstOrNull {
                        it.contentDesc.equals("Settings", ignoreCase = true) || it.text.equals("Settings", ignoreCase = true)
                    }
                    settingsNode?.performClick()
                }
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
