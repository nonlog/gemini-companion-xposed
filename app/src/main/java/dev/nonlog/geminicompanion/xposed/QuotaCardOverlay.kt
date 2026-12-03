package dev.nonlog.geminicompanion.xposed

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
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
import android.webkit.CookieManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import dev.nonlog.geminicompanion.model.CompanionSettings
import dev.nonlog.geminicompanion.model.QuotaParser
import dev.nonlog.geminicompanion.model.QuotaSnapshot
import dev.nonlog.geminicompanion.model.QuotaWindow
import dev.nonlog.geminicompanion.storage.CompanionBridge
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class QuotaCardOverlay(
    private val activity: Activity,
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
    private val onSettingsChanged: (CompanionSettings) -> Unit,
) {
    private val executor = Executors.newSingleThreadExecutor()
    private val refreshInFlight = AtomicBoolean(false)

    private var badgeContainer: LinearLayout? = null
    private var row5hBar: View? = null
    private var row5hVal: TextView? = null
    private var rowWkBar: View? = null
    private var rowWkVal: TextView? = null
    private var latestQuota: QuotaSnapshot? = null
    private var lastGraphqlAttemptAt = 0L

    fun loadInitial() {
        latestQuota = CompanionBridge.loadQuota(activity)
    }

    fun onNativeUsageNodesObserved(nodes: List<UiNodeSnapshot>) {
        val lines = nodes.mapNotNull { it.text.takeIf { s -> s.isNotBlank() } }
        val parsed = QuotaParser.parseNativeUsageLines(lines) ?: return
        val prev = latestQuota
        val changed = prev == null ||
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

    fun attachOrUpdate(drawerContainer: ViewGroup, settings: CompanionSettings, drawerVisible: Boolean) {
        if (!settings.enabled || !settings.quotaCardEnabled || !drawerVisible) {
            badgeContainer?.visibility = View.GONE
            return
        }

        val badge = ensureBadgeView(drawerContainer)
        val wasVisible = badge.visibility == View.VISIBLE
        if (!wasVisible) {
            badge.visibility = View.VISIBLE
            badge.bringToFront()
        }
        renderBadge(settings)

        val now = System.currentTimeMillis()
        val stale = latestQuota == null || (now - (latestQuota?.fetchedAtMs ?: 0L)) > 60_000L
        if (stale && now - lastGraphqlAttemptAt > 45_000L) {
            lastGraphqlAttemptAt = now
            refreshQuotaFromGraphql(force = false)
        }
    }

    fun hide() {
        badgeContainer?.visibility = View.GONE
    }

    private fun dp(v: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v, activity.resources.displayMetrics
    ).toInt()

    private fun isDarkTheme(): Boolean {
        val mask = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return mask == Configuration.UI_MODE_NIGHT_YES
    }

    private fun ensureBadgeView(drawerContainer: ViewGroup): LinearLayout {
        badgeContainer?.let { existing ->
            if (existing.parent !== drawerContainer) {
                (existing.parent as? ViewGroup)?.removeView(existing)
                drawerContainer.addView(existing)
            }
            return existing
        }

        val dark = isDarkTheme()
        val textColor = if (dark) Color.parseColor("#C4C7C5") else Color.parseColor("#5F6368")
        val trackColor = if (dark) Color.parseColor("#2E3136") else Color.parseColor("#E0E3E7")
        val bgColor = if (dark) Color.parseColor("#CC1E1F22") else Color.parseColor("#E6F3F6FC")

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dp(12f).toFloat()
            }
            elevation = dp(4f).toFloat()
            isClickable = true
            isFocusable = true
            setOnClickListener { showQuotaDialog() }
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
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(textColor)
                layoutParams = LinearLayout.LayoutParams(dp(22f), ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val track = FrameLayout(activity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(58f), dp(4f)).apply {
                    marginStart = dp(4f)
                    marginEnd = dp(6f)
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
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(textColor)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(dp(34f), ViewGroup.LayoutParams.WRAP_CONTENT)
            }

            row.addView(lbl)
            row.addView(track)
            row.addView(pctTv)
            return Triple(row, fill, pctTv)
        }

        val (r5h, fill5h, val5h) = buildRow("5h", if (dark) "#A8C7FA" else "#0B57D0", topMarginDp = 0f)
        val (rWk, fillWk, valWk) = buildRow("7d", if (dark) "#7CACF8" else "#4C8DF6", topMarginDp = 4f)

        card.addView(r5h)
        card.addView(rWk)

        // Mount in the bottom-center gap between "Adam ULTRA" (left) and "Settings" gear (right)
        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
        ).apply {
            bottomMargin = dp(18f)
            marginStart = dp(24f)
        }
        card.layoutParams = lp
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
            usedPct >= 85 -> Color.parseColor(if (dark) "#F28B82" else "#D93025")
            usedPct >= 60 -> Color.parseColor(if (dark) "#FDD663" else "#D97706")
            else -> Color.parseColor(defaultHex)
        }
    }

    private fun renderBadge(settings: CompanionSettings) {
        val snap = latestQuota
        val dark = isDarkTheme()
        val trackWidthPx = dp(58f)

        fun updateRow(win: QuotaWindow?, fill: View?, tv: TextView?, defaultHex: String) {
            if (fill == null || tv == null) return
            if (win == null) {
                tv.text = "--%"
                fill.layoutParams = fill.layoutParams.apply { width = 0 }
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
        updateRow(snap?.weekly, rowWkBar, rowWkVal, if (dark) "#7CACF8" else "#4C8DF6")
    }

    fun refreshQuotaFromGraphql(force: Boolean) {
        if (!refreshInFlight.compareAndSet(false, true)) return
        executor.execute {
            try {
                val cookie = runCatching {
                    CookieManager.getInstance().getCookie("https://gemini.google.com")
                }.getOrNull().orEmpty()
                if (cookie.isBlank()) return@execute

                val signatures = listOf(
                    "2/dWbCvkVB0X16r9NPnxifeOAAqdCqMf0xeWvau9yPy7g=",
                    "2/eV2urSc0npZclHCYNGf6nOVD14WHCs52VfsJoHiZgEs=",
                )
                val vars = """{"g1Request":{"entrypoints":["GEMINI_USAGE_SETTINGS_UPGRADE_BANNER"]},"workspaceRequest":{"recommendationsForSurfaceRequests":[]}}"""

                for (sig in signatures) {
                    val urlStr = "https://gemini.google.com/_/BardChatUi/graphql/schemas/GEMINI_WEB_GRAPHQL/executeQuery" +
                        "?query_signature=${URLEncoder.encode(sig, "UTF-8")}" +
                        "&variables=${URLEncoder.encode(vars, "UTF-8")}"
                    val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 8000
                        readTimeout = 8000
                        setRequestProperty("Cookie", cookie)
                        setRequestProperty("Accept", "application/json")
                        setRequestProperty("Referer", "https://gemini.google.com/usage")
                    }
                    try {
                        if (conn.responseCode == 200) {
                            val body = conn.inputStream.bufferedReader().use { it.readText() }
                            val parsed = QuotaParser.parseGraphqlResponse(body)
                            if (parsed != null && parsed.hasData) {
                                latestQuota = parsed
                                CompanionBridge.saveQuota(activity, parsed)
                                mainHandler.post { renderBadge(CompanionBridge.loadSettings(activity)) }
                                return@execute
                            }
                        }
                    } finally {
                        conn.disconnect()
                    }
                }
            } catch (_: Throwable) {
                // Keep cached / native-captured quota
            } finally {
                refreshInFlight.set(false)
            }
        }
    }

    private fun showQuotaDialog() {
        val settings = CompanionBridge.loadSettings(activity)
        val snap = latestQuota ?: CompanionBridge.loadQuota(activity)
        latestQuota = snap

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(14f), dp(20f), dp(8f))
        }

        fun addMetricBlock(title: String, win: QuotaWindow?, isWeekly: Boolean) {
            val head = TextView(activity).apply {
                val pctText = if (win == null) "Unavailable"
                else if (settings.showRemainingMode) "${win.remainingPct}% left (${win.usedPct}% used)"
                else "${win.usedPct}% used (${win.remainingPct}% left)"
                text = "$title · $pctText"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
            }
            val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = if (win == null) 0 else if (settings.showRemainingMode) win.remainingPct else win.usedPct
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(10f)).apply {
                    topMargin = dp(4f)
                    bottomMargin = dp(4f)
                }
            }
            val sub = TextView(activity).apply {
                text = win?.formatReset(isWeekly = isWeekly) ?: "Open Settings → Usage limits once to sync"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                alpha = 0.75f
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(12f)
                }
            }
            container.addView(head)
            container.addView(bar)
            container.addView(sub)
        }

        addMetricBlock("5-hour limit", snap?.fiveHour, false)
        addMetricBlock("Weekly limit", snap?.weekly, true)

        val autoHighLabel = if (settings.autoHighEnabled) "Auto High: ON" else "Auto High: OFF"
        val modeLabel = if (settings.showRemainingMode) "Switch to Used %" else "Switch to Left %"

        AlertDialog.Builder(activity)
            .setTitle("Usage limits${snap?.tier?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()}")
            .setView(container)
            .setPositiveButton("Refresh") { _, _ -> refreshQuotaFromGraphql(force = true) }
            .setNeutralButton(autoHighLabel) { _, _ ->
                val next = settings.copy(autoHighEnabled = !settings.autoHighEnabled)
                CompanionBridge.saveSettings(activity, next)
                onSettingsChanged(next)
            }
            .setNegativeButton(modeLabel) { _, _ ->
                val next = settings.copy(showRemainingMode = !settings.showRemainingMode)
                CompanionBridge.saveSettings(activity, next)
                onSettingsChanged(next)
                renderBadge(next)
            }
            .show()
    }
}
