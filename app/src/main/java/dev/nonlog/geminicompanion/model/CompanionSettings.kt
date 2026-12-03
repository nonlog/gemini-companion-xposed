package dev.nonlog.geminicompanion.model

import org.json.JSONObject

data class CompanionSettings(
    val enabled: Boolean = true,
    val projectsEnabled: Boolean = true,
    val quotaCardEnabled: Boolean = true,
    val autoHighEnabled: Boolean = true,
    val showRemainingMode: Boolean = false,
) {
    fun toJsonString(): String = JSONObject().apply {
        put("enabled", enabled)
        put("projectsEnabled", projectsEnabled)
        put("quotaCardEnabled", quotaCardEnabled)
        put("autoHighEnabled", autoHighEnabled)
        put("showRemainingMode", showRemainingMode)
    }.toString()

    companion object {
        fun fromJsonString(raw: String?): CompanionSettings {
            if (raw.isNullOrBlank()) return CompanionSettings()
            return try {
                val obj = JSONObject(raw)
                CompanionSettings(
                    enabled = obj.optBoolean("enabled", true),
                    projectsEnabled = obj.optBoolean("projectsEnabled", true),
                    quotaCardEnabled = obj.optBoolean("quotaCardEnabled", true),
                    autoHighEnabled = obj.optBoolean("autoHighEnabled", true),
                    showRemainingMode = obj.optBoolean("showRemainingMode", false),
                )
            } catch (_: Throwable) {
                CompanionSettings()
            }
        }
    }
}
