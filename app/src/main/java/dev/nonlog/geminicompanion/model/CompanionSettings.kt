package dev.nonlog.geminicompanion.model

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

data class QuickMentionPreset(
    val id: String,
    val label: String,
    val tools: List<String>,
)

data class CompanionSettings(
    val enabled: Boolean = true,
    val projectsEnabled: Boolean = true,
    val replaceNotebooks: Boolean = true,
    val compactTopNav: Boolean = true,
    val quotaCardEnabled: Boolean = true,
    val autoThinkingLevel: String = LEVEL_HIGH,
    val showRemainingMode: Boolean = false,
    val quickMentionEnabled: Boolean = true,
    val quickMentionPresets: List<QuickMentionPreset> = defaultQuickMentionPresets(),
    val webdavEnabled: Boolean = false,
    val webdavUrl: String = "",
    val webdavUsername: String = "",
    val webdavPassword: String = "",
    val webdavPath: String = "gemini-projects.json",
    val webdavAutoSync: Boolean = true,
    val webdavLastSyncAt: Long = 0L,
    val autoRenameEnabled: Boolean = false,
    val autoRenameApiUrl: String = "",
    val autoRenameApiKey: String = "",
    val autoRenameModel: String = DEFAULT_AUTO_RENAME_MODEL,
) {
    val autoHighEnabled: Boolean
        get() = normalizeThinkingLevel(autoThinkingLevel) != LEVEL_OFF

    val normalizedThinkingLevel: String
        get() = normalizeThinkingLevel(autoThinkingLevel)

    val normalizedQuickMentionPresets: List<QuickMentionPreset>
        get() = normalizeQuickMentionPresets(quickMentionPresets)

    val hasValidWebDav: Boolean
        get() = webdavEnabled && webdavUrl.trim().isNotEmpty()

    val normalizedAutoRenameModel: String
        get() = autoRenameModel.trim().ifEmpty { DEFAULT_AUTO_RENAME_MODEL }

    val hasValidAutoRename: Boolean
        get() = autoRenameEnabled && autoRenameApiKey.trim().isNotEmpty()

    fun nextAutoThinkingLevel(): String = when (normalizedThinkingLevel) {
        LEVEL_HIGH -> LEVEL_MEDIUM
        LEVEL_MEDIUM -> LEVEL_OFF
        else -> LEVEL_HIGH
    }

    fun toJsonString(): String = JSONObject().apply {
        put("enabled", enabled)
        put("projectsEnabled", projectsEnabled)
        put("replaceNotebooks", replaceNotebooks)
        put("compactTopNav", compactTopNav)
        put("quotaCardEnabled", quotaCardEnabled)
        put("autoThinkingLevel", normalizedThinkingLevel)
        put("autoHighEnabled", autoHighEnabled)
        put("showRemainingMode", showRemainingMode)
        put("quickMentionEnabled", quickMentionEnabled)
        put("quickMentionPresets", presetsToJsonArray(normalizedQuickMentionPresets))
        put("webdavEnabled", webdavEnabled)
        put("webdavUrl", webdavUrl)
        put("webdavUsername", webdavUsername)
        put("webdavPassword", webdavPassword)
        put("webdavPath", webdavPath)
        put("webdavAutoSync", webdavAutoSync)
        put("webdavLastSyncAt", webdavLastSyncAt)
        put("autoRenameEnabled", autoRenameEnabled)
        put("autoRenameApiUrl", autoRenameApiUrl)
        put("autoRenameApiKey", autoRenameApiKey)
        put("autoRenameModel", normalizedAutoRenameModel)
    }.toString()

    companion object {
        const val LEVEL_OFF = "off"
        const val LEVEL_MEDIUM = "medium"
        const val LEVEL_HIGH = "high"
        const val DEFAULT_AUTO_RENAME_MODEL = "gemini-flash-lite-latest"

        fun normalizeMentionName(raw: String?): String =
            raw.orEmpty()
                .trim()
                .replace(Regex("^@+"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
                .lowercase(Locale.US)

        fun defaultQuickMentionPresets(): List<QuickMentionPreset> = listOf(
            QuickMentionPreset("dual", "Executor + Gemini Dev", listOf("Executor", "Gemini Dev")),
            QuickMentionPreset("executor", "Executor", listOf("Executor")),
            QuickMentionPreset("gemini_dev", "Gemini Dev", listOf("Gemini Dev")),
        )

        fun renameToolAcrossPresets(
            presets: List<QuickMentionPreset>,
            oldName: String,
            newName: String,
        ): List<QuickMentionPreset> {
            val oldClean = oldName.trim().replace(Regex("^@+"), "").replace(Regex("\\s+"), " ").trim()
            val newClean = newName.trim().replace(Regex("^@+"), "").replace(Regex("\\s+"), " ").trim()
            val oldNorm = normalizeMentionName(oldClean)
            if (oldNorm.isEmpty() || newClean.isEmpty()) return presets
            val regex = Regex(Regex.escape(oldClean), RegexOption.IGNORE_CASE)
            return presets.map { preset ->
                var changed = false
                val seen = HashSet<String>()
                val nextTools = ArrayList<String>(preset.tools.size)
                for (t in preset.tools) {
                    val isHit = normalizeMentionName(t) == oldNorm
                    if (isHit) changed = true
                    val replaced = if (isHit) newClean else t
                    val norm = normalizeMentionName(replaced)
                    if (norm.isNotEmpty() && seen.add(norm)) {
                        nextTools.add(replaced)
                    }
                }
                if (!changed) {
                    preset
                } else {
                    val oldAutoLabel = preset.tools.joinToString(" + ")
                    val curLabel = preset.label.trim()
                    val nextLabel = if (curLabel.isEmpty() || curLabel == oldAutoLabel) {
                        nextTools.joinToString(" + ")
                    } else {
                        curLabel.replace(regex, newClean)
                    }
                    preset.copy(label = nextLabel, tools = nextTools)
                }
            }
        }

        fun normalizeQuickMentionPresets(raw: List<QuickMentionPreset>?): List<QuickMentionPreset> {
            if (raw.isNullOrEmpty()) return defaultQuickMentionPresets()
            val out = ArrayList<QuickMentionPreset>(raw.size)
            val seenIds = HashSet<String>()
            raw.forEachIndexed { idx, item ->
                val seenTools = HashSet<String>()
                val cleanTools = ArrayList<String>()
                for (t in item.tools) {
                    val cleaned = t.trim().replace(Regex("^@+"), "").replace(Regex("\\s+"), " ").trim()
                    val norm = normalizeMentionName(cleaned)
                    if (norm.isNotEmpty() && seenTools.add(norm)) {
                        cleanTools.add(cleaned)
                    }
                }
                if (cleanTools.isEmpty()) return@forEachIndexed
                val label = item.label.trim().ifEmpty { cleanTools.joinToString(" + ") }
                var id = item.id.trim().ifEmpty { "preset_${idx + 1}" }
                if (!seenIds.add(id)) {
                    id = "preset_${idx + 1}_${out.size}"
                    seenIds.add(id)
                }
                out.add(QuickMentionPreset(id = id, label = label, tools = cleanTools))
            }
            return if (out.isEmpty()) defaultQuickMentionPresets() else out
        }

        fun parseQuickMentionPresetsText(text: String?): List<QuickMentionPreset> {
            val lines = text.orEmpty()
                .split('\n', '\r')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            val parsed = ArrayList<QuickMentionPreset>()
            lines.forEachIndexed { idx, line ->
                val enColon = line.indexOf(':')
                val zhColon = line.indexOf('：')
                val splitIdx = when {
                    enColon > 0 && zhColon > 0 -> minOf(enColon, zhColon)
                    else -> maxOf(enColon, zhColon)
                }
                val label: String
                val toolsPart: String
                if (splitIdx > 0) {
                    label = line.substring(0, splitIdx).trim()
                    toolsPart = line.substring(splitIdx + 1).trim()
                } else {
                    label = ""
                    toolsPart = line
                }
                val tools = toolsPart
                    .split(Regex("[,，+|]+"))
                    .map { it.trim().replace(Regex("^@+"), "").replace(Regex("\\s+"), " ").trim() }
                    .filter { it.isNotEmpty() }
                if (tools.isNotEmpty()) {
                    parsed.add(
                        QuickMentionPreset(
                            id = "preset_${idx + 1}",
                            label = label.ifEmpty { tools.joinToString(" + ") },
                            tools = tools,
                        )
                    )
                }
            }
            return normalizeQuickMentionPresets(parsed)
        }

        fun formatQuickMentionPresetsText(presets: List<QuickMentionPreset>): String =
            normalizeQuickMentionPresets(presets).joinToString("\n") { p ->
                "${p.label}: ${p.tools.joinToString(", ")}"
            }

        fun presetsToJsonArray(presets: List<QuickMentionPreset>): JSONArray = JSONArray().apply {
            for (p in normalizeQuickMentionPresets(presets)) {
                put(
                    JSONObject().apply {
                        put("id", p.id)
                        put("label", p.label)
                        put("tools", JSONArray(p.tools))
                    }
                )
            }
        }

        fun presetsFromJsonArray(arr: JSONArray?): List<QuickMentionPreset> {
            if (arr == null || arr.length() == 0) return defaultQuickMentionPresets()
            val list = ArrayList<QuickMentionPreset>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val toolsArr = obj.optJSONArray("tools") ?: continue
                val tools = ArrayList<String>(toolsArr.length())
                for (j in 0 until toolsArr.length()) {
                    val t = toolsArr.optString(j, "").trim()
                    if (t.isNotEmpty()) tools.add(t)
                }
                if (tools.isNotEmpty()) {
                    list.add(
                        QuickMentionPreset(
                            id = obj.optString("id", "preset_${i + 1}"),
                            label = obj.optString("label", ""),
                            tools = tools,
                        )
                    )
                }
            }
            return normalizeQuickMentionPresets(list)
        }

        fun filterPendingMentionTools(
            requested: List<String>,
            existingText: CharSequence?,
        ): Pair<List<String>, List<String>> {
            val existingNorm = existingText?.toString()
                .orEmpty()
                .replace('\uFEFF', ' ')
                .replace('\uFFFC', ' ')
                .replace(Regex("\\s+"), " ")
                .lowercase(Locale.US)
            val pending = ArrayList<String>()
            val skipped = ArrayList<String>()
            val seen = HashSet<String>()
            for (raw in requested) {
                val clean = raw.trim().replace(Regex("^@+"), "").replace(Regex("\\s+"), " ").trim()
                val norm = normalizeMentionName(clean)
                if (norm.isEmpty() || !seen.add(norm)) continue
                val escaped = Regex.escape(norm)
                val alreadyPresent = Regex("""(?:^|\s)@$escaped(?=\s|$|[.,!?;:，。！？])""").containsMatchIn(existingNorm)
                if (alreadyPresent) {
                    skipped.add(clean)
                } else {
                    pending.add(clean)
                }
            }
            return pending to skipped
        }

        fun normalizeThinkingLevel(raw: String?): String = when (raw?.trim()?.lowercase()) {
            LEVEL_OFF, "0", "false", "none" -> LEVEL_OFF
            LEVEL_MEDIUM, "med", "mid" -> LEVEL_MEDIUM
            LEVEL_HIGH, "1", "true" -> LEVEL_HIGH
            else -> LEVEL_HIGH
        }

        fun fromJsonString(raw: String?): CompanionSettings {
            if (raw.isNullOrBlank()) return CompanionSettings()
            return try {
                val obj = JSONObject(raw)
                val level = if (obj.has("autoThinkingLevel")) {
                    normalizeThinkingLevel(obj.optString("autoThinkingLevel", LEVEL_HIGH))
                } else {
                    if (obj.optBoolean("autoHighEnabled", true)) LEVEL_HIGH else LEVEL_OFF
                }
                CompanionSettings(
                    enabled = obj.optBoolean("enabled", true),
                    projectsEnabled = obj.optBoolean("projectsEnabled", true),
                    replaceNotebooks = obj.optBoolean("replaceNotebooks", true),
                    compactTopNav = obj.optBoolean("compactTopNav", true),
                    quotaCardEnabled = obj.optBoolean("quotaCardEnabled", true),
                    autoThinkingLevel = level,
                    showRemainingMode = obj.optBoolean("showRemainingMode", false),
                    quickMentionEnabled = obj.optBoolean("quickMentionEnabled", true),
                    quickMentionPresets = presetsFromJsonArray(obj.optJSONArray("quickMentionPresets")),
                    webdavEnabled = obj.optBoolean("webdavEnabled", false),
                    webdavUrl = obj.optString("webdavUrl", "").trim(),
                    webdavUsername = obj.optString("webdavUsername", "").trim(),
                    webdavPassword = obj.optString("webdavPassword", ""),
                    webdavPath = obj.optString("webdavPath", "gemini-projects.json").trim().ifEmpty { "gemini-projects.json" },
                    webdavAutoSync = obj.optBoolean("webdavAutoSync", true),
                    webdavLastSyncAt = obj.optLong("webdavLastSyncAt", 0L),
                    autoRenameEnabled = obj.optBoolean("autoRenameEnabled", false),
                    autoRenameApiUrl = obj.optString("autoRenameApiUrl", "").trim(),
                    autoRenameApiKey = obj.optString("autoRenameApiKey", "").trim(),
                    autoRenameModel = obj.optString("autoRenameModel", DEFAULT_AUTO_RENAME_MODEL)
                        .trim()
                        .ifEmpty { DEFAULT_AUTO_RENAME_MODEL },
                )
            } catch (_: Throwable) {
                CompanionSettings()
            }
        }
    }
}
