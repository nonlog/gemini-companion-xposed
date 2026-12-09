package dev.nonlog.geminicompanion.model

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class QuotaWindow(
    val usedPct: Int,
    val resetAtMs: Long? = null,
    val resetLabel: String? = null,
) {
    val remainingPct: Int get() = max(0, 100 - usedPct)

    fun formatReset(nowMs: Long = System.currentTimeMillis(), isWeekly: Boolean = false): String {
        if (!resetLabel.isNullOrBlank() && resetAtMs == null) return resetLabel
        val target = resetAtMs ?: return resetLabel ?: "Reset time unavailable"
        val diffMs = target - nowMs
        if (diffMs <= 0L) return "Refreshing soon"
        val totalMinutes = max(1L, ceil(diffMs / 60000.0).toLong())
        val days = totalMinutes / 1440L
        val hours = (totalMinutes % 1440L) / 60L
        val mins = totalMinutes % 60L
        val zdt = Instant.ofEpochMilli(target).atZone(ZoneId.systemDefault())
        val hhmm = DateTimeFormatter.ofPattern("HH:mm", Locale.US).format(zdt)
        return if (isWeekly || days >= 1L) {
            val dayLabel = DateTimeFormatter.ofPattern("EEE", Locale.US).format(zdt)
            val rel = if (days > 0) "${days}d ${hours}h" else "${hours}h ${mins}m"
            "Resets in $rel · $dayLabel $hhmm"
        } else {
            val rel = if (hours > 0) "${hours}h ${mins}m" else "${mins}m"
            "Resets in $rel · $hhmm"
        }
    }
}

data class QuotaSnapshot(
    val tier: String = "",
    val fiveHour: QuotaWindow? = null,
    val weekly: QuotaWindow? = null,
    val fetchedAtMs: Long = System.currentTimeMillis(),
    val source: String = "unknown",
) {
    val hasData: Boolean get() = fiveHour != null || weekly != null

    fun isPollutedTier0(): Boolean {
        val isTier0 = tier.equals("TIER0", ignoreCase = true)
        val allZero = (fiveHour?.usedPct ?: 0) == 0 && (weekly?.usedPct ?: 0) == 0
        return isTier0 && allZero
    }

    fun isEquivalentTo(other: QuotaSnapshot?): Boolean {
        if (other == null) return false
        return tier.equals(other.tier, ignoreCase = true) &&
            fiveHour?.usedPct == other.fiveHour?.usedPct &&
            fiveHour?.resetAtMs == other.fiveHour?.resetAtMs &&
            weekly?.usedPct == other.weekly?.usedPct &&
            weekly?.resetAtMs == other.weekly?.resetAtMs
    }

    fun toJsonString(): String {
        val obj = JSONObject()
        obj.put("tier", tier)
        obj.put("fetchedAtMs", fetchedAtMs)
        obj.put("source", source)
        fiveHour?.let {
            obj.put("fiveHour", JSONObject().apply {
                put("usedPct", it.usedPct)
                if (it.resetAtMs != null) put("resetAtMs", it.resetAtMs)
                if (it.resetLabel != null) put("resetLabel", it.resetLabel)
            })
        }
        weekly?.let {
            obj.put("weekly", JSONObject().apply {
                put("usedPct", it.usedPct)
                if (it.resetAtMs != null) put("resetAtMs", it.resetAtMs)
                if (it.resetLabel != null) put("resetLabel", it.resetLabel)
            })
        }
        return obj.toString()
    }

    companion object {
        private const val WINDOW_DRIFT_TOLERANCE_MS = 120_000L
        private const val OLDER_WINDOW_MARGIN_MS = 60_000L
        private const val NO_RESET_ROLLBACK_WINDOW_MS = 15 * 60_000L

        private fun isWindowRegression(
            current: QuotaWindow?,
            incoming: QuotaWindow?,
            currentFetchedAtMs: Long,
            incomingFetchedAtMs: Long,
        ): Boolean {
            if (current == null || incoming == null) return false
            val curReset = current.resetAtMs
            val incReset = incoming.resetAtMs
            if (curReset != null && incReset != null) {
                if (incReset < curReset - OLDER_WINDOW_MARGIN_MS) return true
                if (incReset > curReset + WINDOW_DRIFT_TOLERANCE_MS) return false
                return incoming.usedPct < current.usedPct
            }
            if (incoming.usedPct < current.usedPct) {
                val sameLabel = !current.resetLabel.isNullOrBlank() &&
                    current.resetLabel.equals(incoming.resetLabel, ignoreCase = true)
                val withinShortWindow = incomingFetchedAtMs - currentFetchedAtMs < NO_RESET_ROLLBACK_WINDOW_MS
                if (sameLabel || withinShortWindow) return true
            }
            return false
        }

        /**
         * Guards against stale UsageLimitsViewModel 60s countdown ticks rolling back a newer quota snapshot
         * within the same 5-hour / weekly reset window, while still allowing real window resets and tier changes.
         */
        fun shouldAcceptUpdate(current: QuotaSnapshot?, incoming: QuotaSnapshot): Boolean {
            if (!incoming.hasData || incoming.isPollutedTier0()) return false
            if (current == null || !current.hasData || current.isPollutedTier0()) return true
            if (current.tier.isNotBlank() &&
                incoming.tier.isNotBlank() &&
                !current.tier.equals(incoming.tier, ignoreCase = true)
            ) {
                return true
            }
            if (isWindowRegression(current.fiveHour, incoming.fiveHour, current.fetchedAtMs, incoming.fetchedAtMs)) {
                return false
            }
            if (isWindowRegression(current.weekly, incoming.weekly, current.fetchedAtMs, incoming.fetchedAtMs)) {
                return false
            }
            return true
        }

        fun fromJsonString(raw: String?): QuotaSnapshot? {
            if (raw.isNullOrBlank()) return null
            return try {
                val obj = JSONObject(raw)
                fun parseWin(key: String): QuotaWindow? {
                    val w = obj.optJSONObject(key) ?: return null
                    if (!w.has("usedPct")) return null
                    return QuotaWindow(
                        usedPct = min(100, max(0, w.optInt("usedPct", 0))),
                        resetAtMs = if (w.has("resetAtMs")) w.optLong("resetAtMs") else null,
                        resetLabel = w.optString("resetLabel", "").ifEmpty { null },
                    )
                }
                val snap = QuotaSnapshot(
                    tier = obj.optString("tier", ""),
                    fiveHour = parseWin("fiveHour"),
                    weekly = parseWin("weekly"),
                    fetchedAtMs = obj.optLong("fetchedAtMs", 0L),
                    source = obj.optString("source", "cache"),
                )
                if (snap.hasData) snap else null
            } catch (_: Throwable) {
                null
            }
        }
    }
}

object QuotaParser {
    private val PCT_RE = Regex("""(\d{1,3})\s*%\s*used""", RegexOption.IGNORE_CASE)
    private val RESET_RE = Regex("""^Resets\s+.+$""", RegexOption.IGNORE_CASE)

    /**
     * Parses Gemini Web's `GEMINI_WEB_GRAPHQL/executeQuery` UsagePageQuery response.
     */
    fun parseGraphqlResponse(rawText: String?, nowMs: Long = System.currentTimeMillis()): QuotaSnapshot? {
        if (rawText.isNullOrBlank()) return null
        val trimmed = rawText.trimStart().removePrefix(")]}'").trimStart()
        if (trimmed.isEmpty() || trimmed.startsWith("<")) return null
        val bracketIdx = trimmed.indexOf('[')
        val jsonText = if (bracketIdx >= 0) trimmed.substring(bracketIdx) else trimmed

        val payloads = try {
            if (jsonText.startsWith("[")) JSONArray(jsonText)
            else JSONArray().put(JSONObject(jsonText))
        } catch (_: Throwable) {
            return null
        }

        for (i in 0 until payloads.length()) {
            val item = payloads.optJSONObject(i) ?: continue
            val info = item.optJSONObject("data")
                ?.optJSONObject("viewer")
                ?.optJSONObject("rpcs")
                ?.optJSONObject("getUsageInfo") ?: continue
            val pools = info.optJSONArray("pools") ?: continue

            fun parsePool(poolType: String): QuotaWindow? {
                for (j in 0 until pools.length()) {
                    val p = pools.optJSONObject(j) ?: continue
                    if (p.optString("poolType") != poolType) continue
                    val pctRaw = p.optDouble("percentageUsed", Double.NaN)
                    if (pctRaw.isNaN() || pctRaw < 0.0) return null
                    val usedPct = min(100, max(0, (pctRaw * 100.0).roundToInt()))
                    val resetIso = p.optJSONObject("gxu")?.optString("windowRefreshesAt", "")
                    val resetMs = try {
                        if (!resetIso.isNullOrBlank()) Instant.parse(resetIso).toEpochMilli() else null
                    } catch (_: Throwable) {
                        null
                    }
                    return QuotaWindow(usedPct = usedPct, resetAtMs = resetMs)
                }
                return null
            }

            val fiveHour = parsePool("GXU_FIVE_HOURLY")
            val weekly = parsePool("GXU_WEEKLY")
            if (fiveHour != null || weekly != null) {
                return QuotaSnapshot(
                    tier = info.optString("subscriptionTier", ""),
                    fiveHour = fiveHour,
                    weekly = weekly,
                    fetchedAtMs = nowMs,
                    source = "graphql",
                )
            }
        }
        return null
    }

    /**
     * Parses visible text lines captured from the native Android Gemini "Usage limits" screen.
     * Example observed on Google App 17.80:
     *   "Usage limits", "ULTRA", "Current usage", "12% used", "Resets at 04:30",
     *   "Weekly limit", "Resets December 8 at 11:30", "4% used"
     */
    fun parseNativeUsageLines(lines: List<String>, nowMs: Long = System.currentTimeMillis()): QuotaSnapshot? {
        val cleaned = lines.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.none { it.equals("Usage limits", ignoreCase = true) || it.equals("Current usage", ignoreCase = true) }) {
            return null
        }

        var tier = ""
        var fiveHourPct: Int? = null
        var fiveHourReset: String? = null
        var weeklyPct: Int? = null
        var weeklyReset: String? = null
        var section = ""

        for (line in cleaned) {
            when {
                line.equals("ULTRA", ignoreCase = true) || line.equals("PRO", ignoreCase = true) -> {
                    tier = line.uppercase(Locale.US)
                }
                line.contains("Current usage", ignoreCase = true) || line.contains("5-hour", ignoreCase = true) -> {
                    section = "5h"
                }
                line.contains("Weekly limit", ignoreCase = true) -> {
                    section = "weekly"
                }
                PCT_RE.containsMatchIn(line) -> {
                    val pct = PCT_RE.find(line)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, 100)
                    if (pct != null) {
                        if (section == "weekly") weeklyPct = pct
                        else if (section == "5h" || fiveHourPct == null) fiveHourPct = pct
                    }
                }
                RESET_RE.matches(line) -> {
                    if (section == "weekly") weeklyReset = line
                    else if (section == "5h" || fiveHourReset == null) fiveHourReset = line
                }
            }
        }

        val fh = fiveHourPct?.let { QuotaWindow(usedPct = it, resetLabel = fiveHourReset) }
        val wk = weeklyPct?.let { QuotaWindow(usedPct = it, resetLabel = weeklyReset) }
        if (fh == null && wk == null) return null
        return QuotaSnapshot(
            tier = tier,
            fiveHour = fh,
            weekly = wk,
            fetchedAtMs = nowMs,
            source = "native_usage_screen",
        )
    }
}
