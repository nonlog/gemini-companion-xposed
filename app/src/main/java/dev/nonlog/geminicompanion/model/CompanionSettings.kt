package dev.nonlog.geminicompanion.model

import org.json.JSONObject

data class CompanionSettings(
    val enabled: Boolean = true,
    val projectsEnabled: Boolean = true,
    val replaceNotebooks: Boolean = true,
    val quotaCardEnabled: Boolean = true,
    val autoHighEnabled: Boolean = true,
    val showRemainingMode: Boolean = false,
    val webdavEnabled: Boolean = false,
    val webdavUrl: String = "",
    val webdavUsername: String = "",
    val webdavPassword: String = "",
    val webdavPath: String = "gemini-projects.json",
    val webdavAutoSync: Boolean = true,
    val webdavLastSyncAt: Long = 0L,
) {
    val hasValidWebDav: Boolean
        get() = webdavEnabled && webdavUrl.trim().isNotEmpty()

    fun toJsonString(): String = JSONObject().apply {
        put("enabled", enabled)
        put("projectsEnabled", projectsEnabled)
        put("replaceNotebooks", replaceNotebooks)
        put("quotaCardEnabled", quotaCardEnabled)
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
        fun fromJsonString(raw: String?): CompanionSettings {
            if (raw.isNullOrBlank()) return CompanionSettings()
            return try {
                val obj = JSONObject(raw)
                CompanionSettings(
                    enabled = obj.optBoolean("enabled", true),
                    projectsEnabled = obj.optBoolean("projectsEnabled", true),
                    replaceNotebooks = obj.optBoolean("replaceNotebooks", true),
                    quotaCardEnabled = obj.optBoolean("quotaCardEnabled", true),
                    autoHighEnabled = obj.optBoolean("autoHighEnabled", true),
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
