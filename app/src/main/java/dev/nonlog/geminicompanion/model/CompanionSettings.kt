package dev.nonlog.geminicompanion.model

import org.json.JSONObject

data class CompanionSettings(
    val enabled: Boolean = true,
    val projectsEnabled: Boolean = true,
    val replaceNotebooks: Boolean = true,
    val compactTopNav: Boolean = true,
    val quotaCardEnabled: Boolean = true,
    val autoThinkingLevel: String = LEVEL_HIGH,
    val showRemainingMode: Boolean = false,
    val webdavEnabled: Boolean = false,
    val webdavUrl: String = "",
    val webdavUsername: String = "",
    val webdavPassword: String = "",
    val webdavPath: String = "gemini-projects.json",
    val webdavAutoSync: Boolean = true,
    val webdavLastSyncAt: Long = 0L,
) {
    val autoHighEnabled: Boolean
        get() = normalizeThinkingLevel(autoThinkingLevel) != LEVEL_OFF

    val normalizedThinkingLevel: String
        get() = normalizeThinkingLevel(autoThinkingLevel)

    val hasValidWebDav: Boolean
        get() = webdavEnabled && webdavUrl.trim().isNotEmpty()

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
        put("webdavEnabled", webdavEnabled)
        put("webdavUrl", webdavUrl)
        put("webdavUsername", webdavUsername)
        put("webdavPassword", webdavPassword)
        put("webdavPath", webdavPath)
        put("webdavAutoSync", webdavAutoSync)
        put("webdavLastSyncAt", webdavLastSyncAt)
    }.toString()

    companion object {
        const val LEVEL_OFF = "off"
        const val LEVEL_MEDIUM = "medium"
        const val LEVEL_HIGH = "high"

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
                    webdavEnabled = obj.optBoolean("webdavEnabled", false),
                    webdavUrl = obj.optString("webdavUrl", "").trim(),
                    webdavUsername = obj.optString("webdavUsername", "").trim(),
                    webdavPassword = obj.optString("webdavPassword", ""),
                    webdavPath = obj.optString("webdavPath", "gemini-projects.json").trim().ifEmpty { "gemini-projects.json" },
                    webdavAutoSync = obj.optBoolean("webdavAutoSync", true),
                    webdavLastSyncAt = obj.optLong("webdavLastSyncAt", 0L),
                )
            } catch (_: Throwable) {
                CompanionSettings()
            }
        }
    }
}
