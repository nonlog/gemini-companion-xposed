package dev.nonlog.geminicompanion.storage

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import dev.nonlog.geminicompanion.model.CompanionSettings
import dev.nonlog.geminicompanion.model.ProjectStoreState
import dev.nonlog.geminicompanion.model.QuotaSnapshot

/**
 * Exported cross-process ContentProvider so the hooked Google App (:search) process and
 * the module SettingsActivity share a single source of truth for Projects, Settings, Quota,
 * and hook heartbeat state without requiring world-readable files.
 */
class CompanionProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val ctx = context ?: return Bundle()
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val out = Bundle()

        when (method) {
            METHOD_GET_SETTINGS -> {
                out.putString(KEY_JSON, prefs.getString(PREF_SETTINGS, CompanionSettings().toJsonString()))
            }
            METHOD_SET_SETTINGS -> {
                if (arg != null) {
                    prefs.edit().putString(PREF_SETTINGS, arg).apply()
                    out.putBoolean(KEY_OK, true)
                }
            }
            METHOD_GET_PROJECTS -> {
                out.putString(KEY_JSON, prefs.getString(PREF_PROJECTS, ProjectStoreState().toJsonString()))
            }
            METHOD_SET_PROJECTS -> {
                if (arg != null) {
                    prefs.edit().putString(PREF_PROJECTS, arg).apply()
                    out.putBoolean(KEY_OK, true)
                }
            }
            METHOD_GET_QUOTA -> {
                out.putString(KEY_JSON, prefs.getString(PREF_QUOTA, ""))
            }
            METHOD_SET_QUOTA -> {
                if (arg != null) {
                    prefs.edit().putString(PREF_QUOTA, arg).apply()
                    out.putBoolean(KEY_OK, true)
                }
            }
            METHOD_HEARTBEAT -> {
                val now = System.currentTimeMillis()
                prefs.edit()
                    .putLong(PREF_HEARTBEAT_AT, now)
                    .putString(PREF_HEARTBEAT_PROCESS, arg.orEmpty())
                    .apply()
                out.putLong(KEY_TIMESTAMP, now)
            }
            METHOD_GET_STATUS -> {
                out.putLong(KEY_TIMESTAMP, prefs.getLong(PREF_HEARTBEAT_AT, 0L))
                out.putString(KEY_PROCESS, prefs.getString(PREF_HEARTBEAT_PROCESS, ""))
            }
        }
        return out
    }

    override fun query(uri: Uri, p: Array<out String>?, s: String?, sa: Array<out String>?, so: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        const val AUTHORITY = "dev.nonlog.geminicompanion.provider"
        val CONTENT_URI: Uri = Uri.parse("content://$AUTHORITY")

        const val PREFS_NAME = "gemini_companion_store_v1"
        const val PREF_SETTINGS = "settings_json"
        const val PREF_PROJECTS = "projects_json"
        const val PREF_QUOTA = "quota_json"
        const val PREF_HEARTBEAT_AT = "heartbeat_at"
        const val PREF_HEARTBEAT_PROCESS = "heartbeat_process"

        const val METHOD_GET_SETTINGS = "get_settings"
        const val METHOD_SET_SETTINGS = "set_settings"
        const val METHOD_GET_PROJECTS = "get_projects"
        const val METHOD_SET_PROJECTS = "set_projects"
        const val METHOD_GET_QUOTA = "get_quota"
        const val METHOD_SET_QUOTA = "set_quota"
        const val METHOD_HEARTBEAT = "heartbeat"
        const val METHOD_GET_STATUS = "get_status"

        const val KEY_JSON = "json"
        const val KEY_OK = "ok"
        const val KEY_TIMESTAMP = "timestamp"
        const val KEY_PROCESS = "process"
    }
}

object CompanionBridge {
    private const val FALLBACK_PREFS = "gxu_android_fallback_store_v1"

    @Volatile
    private var providerAvailable: Boolean = true

    @Volatile
    private var remotePrefs: android.content.SharedPreferences? = null

    fun setRemotePreferences(prefs: android.content.SharedPreferences?) {
        remotePrefs = prefs
    }

    private fun safeCall(context: Context, method: String, arg: String? = null): Bundle? {
        if (!providerAvailable) return null
        return try {
            context.contentResolver.call(CompanionProvider.CONTENT_URI, method, arg, null)
        } catch (t: Throwable) {
            if (t is IllegalArgumentException && t.message?.contains("Unknown authority") == true) {
                providerAvailable = false
                android.util.Log.i(
                    "GeminiCompanion",
                    "CompanionProvider hidden from host process; using local + remote preferences",
                )
            } else {
                android.util.Log.w("GeminiCompanion", "CompanionBridge.safeCall($method) failed: ${t.javaClass.simpleName}: ${t.message}")
            }
            null
        }
    }

    fun loadSettings(context: Context): CompanionSettings {
        val raw = safeCall(context, CompanionProvider.METHOD_GET_SETTINGS)?.getString(CompanionProvider.KEY_JSON)
            ?: remotePrefs?.getString(CompanionProvider.PREF_SETTINGS, null)
            ?: context.getSharedPreferences(FALLBACK_PREFS, Context.MODE_PRIVATE).getString("settings", null)
        return CompanionSettings.fromJsonString(raw)
    }

    fun saveSettings(context: Context, settings: CompanionSettings) {
        val json = settings.toJsonString()
        context.getSharedPreferences(FALLBACK_PREFS, Context.MODE_PRIVATE).edit().putString("settings", json).apply()
        safeCall(context, CompanionProvider.METHOD_SET_SETTINGS, json)
    }

    fun loadProjects(context: Context): ProjectStoreState {
        val raw = safeCall(context, CompanionProvider.METHOD_GET_PROJECTS)?.getString(CompanionProvider.KEY_JSON)
            ?: context.getSharedPreferences(FALLBACK_PREFS, Context.MODE_PRIVATE).getString("projects", null)
            ?: remotePrefs?.getString(CompanionProvider.PREF_PROJECTS, null)
        return ProjectStoreState.fromJsonString(raw)
    }

    fun saveProjects(context: Context, state: ProjectStoreState) {
        val json = state.toJsonString()
        context.getSharedPreferences(FALLBACK_PREFS, Context.MODE_PRIVATE).edit().putString("projects", json).apply()
        safeCall(context, CompanionProvider.METHOD_SET_PROJECTS, json)
    }

    fun loadQuota(context: Context): QuotaSnapshot? {
        val raw = safeCall(context, CompanionProvider.METHOD_GET_QUOTA)?.getString(CompanionProvider.KEY_JSON)
            ?: context.getSharedPreferences(FALLBACK_PREFS, Context.MODE_PRIVATE).getString("quota", null)
            ?: remotePrefs?.getString(CompanionProvider.PREF_QUOTA, null)
        return QuotaSnapshot.fromJsonString(raw)
    }

    fun saveQuota(context: Context, snapshot: QuotaSnapshot) {
        val json = snapshot.toJsonString()
        context.getSharedPreferences(FALLBACK_PREFS, Context.MODE_PRIVATE).edit().putString("quota", json).apply()
        safeCall(context, CompanionProvider.METHOD_SET_QUOTA, json)
    }

    fun recordHeartbeat(context: Context, processName: String) {
        safeCall(context, CompanionProvider.METHOD_HEARTBEAT, processName)
    }

    fun getHeartbeatStatus(context: Context): Pair<Long, String> {
        val b = safeCall(context, CompanionProvider.METHOD_GET_STATUS)
        val ts = b?.getLong(CompanionProvider.KEY_TIMESTAMP, 0L) ?: 0L
        val proc = b?.getString(CompanionProvider.KEY_PROCESS, "").orEmpty()
        return ts to proc
    }
}
