package dev.nonlog.geminicompanion.storage

import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import dev.nonlog.geminicompanion.model.CompanionSettings
import dev.nonlog.geminicompanion.model.ProjectStoreState
import dev.nonlog.geminicompanion.model.QuotaSnapshot

/**
 * Exported cross-process ContentProvider so the module SettingsActivity (and any visible
 * caller) shares a single source of truth for Projects, Settings, Quota, and heartbeat state.
 */
class CompanionProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val ctx = context ?: return Bundle()
        val prefs = openModulePrefs(ctx)
        val out = Bundle()

        when (method) {
            METHOD_GET_SETTINGS -> {
                out.putString(KEY_JSON, prefs.getString(PREF_SETTINGS, CompanionSettings().toJsonString()))
                out.putLong(KEY_TIMESTAMP, prefs.getLong(PREF_SETTINGS_AT, 0L))
            }
            METHOD_SET_SETTINGS -> {
                if (arg != null) {
                    val now = extras?.getLong(KEY_TIMESTAMP, 0L)?.takeIf { it > 0L } ?: System.currentTimeMillis()
                    prefs.edit()
                        .putString(PREF_SETTINGS, arg)
                        .putLong(PREF_SETTINGS_AT, now)
                        .apply()
                    out.putBoolean(KEY_OK, true)
                }
            }
            METHOD_GET_PROJECTS -> {
                out.putString(KEY_JSON, prefs.getString(PREF_PROJECTS, ProjectStoreState().toJsonString()))
                out.putLong(KEY_TIMESTAMP, prefs.getLong(PREF_PROJECTS_AT, 0L))
            }
            METHOD_SET_PROJECTS -> {
                if (arg != null) {
                    val now = extras?.getLong(KEY_TIMESTAMP, 0L)?.takeIf { it > 0L } ?: System.currentTimeMillis()
                    prefs.edit()
                        .putString(PREF_PROJECTS, arg)
                        .putLong(PREF_PROJECTS_AT, now)
                        .apply()
                    out.putBoolean(KEY_OK, true)
                }
            }
            METHOD_GET_QUOTA -> {
                out.putString(KEY_JSON, prefs.getString(PREF_QUOTA, ""))
                out.putLong(KEY_TIMESTAMP, prefs.getLong(PREF_QUOTA_AT, 0L))
            }
            METHOD_SET_QUOTA -> {
                if (arg != null) {
                    val now = extras?.getLong(KEY_TIMESTAMP, 0L)?.takeIf { it > 0L } ?: System.currentTimeMillis()
                    prefs.edit()
                        .putString(PREF_QUOTA, arg)
                        .putLong(PREF_QUOTA_AT, now)
                        .apply()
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
        const val MODULE_PACKAGE = "dev.nonlog.geminicompanion"
        const val AUTHORITY = "$MODULE_PACKAGE.provider"
        val CONTENT_URI: Uri = Uri.parse("content://$AUTHORITY")

        const val ACTION_SYNC_STATE = "$MODULE_PACKAGE.ACTION_SYNC_STATE"
        const val ACTION_PUSH_SETTINGS = "$MODULE_PACKAGE.ACTION_PUSH_SETTINGS"
        const val ACTION_LOCAL_UPDATED = "$MODULE_PACKAGE.ACTION_LOCAL_UPDATED"
        const val GOOGLE_APP_PACKAGE = "com.google.android.googlequicksearchbox"

        @Suppress("DEPRECATION")
        fun openModulePrefs(context: Context): android.content.SharedPreferences {
            return runCatching {
                context.getSharedPreferences(PREFS_NAME, Context.MODE_WORLD_READABLE)
            }.getOrElse {
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            }
        }
        const val EXTRA_KIND = "kind"
        const val EXTRA_JSON = "json"
        const val EXTRA_UPDATED_AT = "updated_at"
        const val EXTRA_PROCESS = "process"

        const val KIND_SETTINGS = "settings"
        const val KIND_PROJECTS = "projects"
        const val KIND_QUOTA = "quota"
        const val KIND_HEARTBEAT = "heartbeat"

        const val PREFS_NAME = "gemini_companion_store_v1"
        const val PREF_SETTINGS = "settings_json"
        const val PREF_SETTINGS_AT = "settings_updated_at"
        const val PREF_PROJECTS = "projects_json"
        const val PREF_PROJECTS_AT = "projects_updated_at"
        const val PREF_QUOTA = "quota_json"
        const val PREF_QUOTA_AT = "quota_updated_at"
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

/**
 * Receives explicit cross-process state sync broadcasts from the hooked Google App process,
 * bypassing Android 11+ ContentProvider package visibility filtering so WebDAV config,
 * Projects, live Quota snapshots, and heartbeat timestamps stay in sync with SettingsActivity.
 */
class CompanionSyncReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != CompanionProvider.ACTION_SYNC_STATE) return
        val kind = intent.getStringExtra(CompanionProvider.EXTRA_KIND) ?: return
        val incomingTs = intent.getLongExtra(CompanionProvider.EXTRA_UPDATED_AT, System.currentTimeMillis())
        val prefs = CompanionProvider.openModulePrefs(context)
        var changed = false

        when (kind) {
            CompanionProvider.KIND_SETTINGS -> {
                val json = intent.getStringExtra(CompanionProvider.EXTRA_JSON) ?: return
                val curTs = prefs.getLong(CompanionProvider.PREF_SETTINGS_AT, 0L)
                if (incomingTs >= curTs) {
                    prefs.edit()
                        .putString(CompanionProvider.PREF_SETTINGS, json)
                        .putLong(CompanionProvider.PREF_SETTINGS_AT, incomingTs)
                        .apply()
                    changed = true
                }
            }
            CompanionProvider.KIND_PROJECTS -> {
                val json = intent.getStringExtra(CompanionProvider.EXTRA_JSON) ?: return
                val curTs = prefs.getLong(CompanionProvider.PREF_PROJECTS_AT, 0L)
                if (incomingTs >= curTs) {
                    prefs.edit()
                        .putString(CompanionProvider.PREF_PROJECTS, json)
                        .putLong(CompanionProvider.PREF_PROJECTS_AT, incomingTs)
                        .apply()
                    changed = true
                }
            }
            CompanionProvider.KIND_QUOTA -> {
                val json = intent.getStringExtra(CompanionProvider.EXTRA_JSON) ?: return
                val curTs = prefs.getLong(CompanionProvider.PREF_QUOTA_AT, 0L)
                if (incomingTs >= curTs) {
                    prefs.edit()
                        .putString(CompanionProvider.PREF_QUOTA, json)
                        .putLong(CompanionProvider.PREF_QUOTA_AT, incomingTs)
                        .apply()
                    changed = true
                }
            }
            CompanionProvider.KIND_HEARTBEAT -> {
                val proc = intent.getStringExtra(CompanionProvider.EXTRA_PROCESS).orEmpty()
                prefs.edit()
                    .putLong(CompanionProvider.PREF_HEARTBEAT_AT, incomingTs)
                    .putString(CompanionProvider.PREF_HEARTBEAT_PROCESS, proc)
                    .apply()
                changed = true
            }
        }

        if (changed) {
            runCatching {
                context.sendBroadcast(
                    Intent(CompanionProvider.ACTION_LOCAL_UPDATED).setPackage(context.packageName)
                )
            }
        }
    }
}

object CompanionBridge {
    private const val FALLBACK_PREFS = "gxu_android_fallback_store_v1"

    @Volatile
    private var providerAvailable: Boolean = true

    @Volatile
    private var remotePrefs: android.content.SharedPreferences? = null

    // Deduplicate read-path sync broadcasts so loadSettings/loadProjects/loadQuota never spam
    // ACTION_SYNC_STATE every 2.5s when remotePrefs is read-only or unavailable.
    private val lastSyncedBroadcastTs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    @Volatile
    private var lastHeartbeatAtMs: Long = 0L

    fun setRemotePreferences(prefs: android.content.SharedPreferences?) {
        remotePrefs = prefs
    }

    private fun safeCall(context: Context, method: String, arg: String? = null, extras: Bundle? = null): Bundle? {
        if (!providerAvailable) return null
        return try {
            context.contentResolver.call(CompanionProvider.CONTENT_URI, method, arg, extras)
        } catch (t: Throwable) {
            if (t is IllegalArgumentException && t.message?.contains("Unknown authority") == true) {
                providerAvailable = false
                android.util.Log.i(
                    "GeminiCompanion",
                    "CompanionProvider hidden from host process; using explicit sync broadcast + remote/local prefs",
                )
            } else {
                android.util.Log.w("GeminiCompanion", "CompanionBridge.safeCall($method) failed: ${t.javaClass.simpleName}: ${t.message}")
            }
            null
        }
    }

    private fun broadcastStateToModule(
        context: Context,
        kind: String,
        json: String? = null,
        updatedAt: Long = System.currentTimeMillis(),
        processName: String? = null,
    ) {
        if (context.packageName == CompanionProvider.MODULE_PACKAGE) return
        runCatching {
            val intent = Intent(CompanionProvider.ACTION_SYNC_STATE).apply {
                setClassName(
                    CompanionProvider.MODULE_PACKAGE,
                    CompanionSyncReceiver::class.java.name,
                )
                addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                putExtra(CompanionProvider.EXTRA_KIND, kind)
                putExtra(CompanionProvider.EXTRA_UPDATED_AT, updatedAt)
                if (json != null) putExtra(CompanionProvider.EXTRA_JSON, json)
                if (processName != null) putExtra(CompanionProvider.EXTRA_PROCESS, processName)
            }
            context.sendBroadcast(intent)
        }.onFailure { t ->
            android.util.Log.w("GeminiCompanion", "broadcastStateToModule($kind) failed: ${t.message}")
        }
    }

    private fun pickNewerJson(
        context: Context,
        kind: String,
        remoteKey: String,
        remoteTsKey: String,
        localKey: String,
        localTsKey: String,
    ): String? {
        val localPrefs = context.getSharedPreferences(FALLBACK_PREFS, Context.MODE_PRIVATE)
        val localRaw = localPrefs.getString(localKey, null)
        val localTs = localPrefs.getLong(localTsKey, if (localRaw != null) 1L else 0L)

        val remote = remotePrefs
        val remoteRaw = runCatching { remote?.getString(remoteKey, null) }.getOrNull()
        val remoteTs = runCatching {
            remote?.getLong(remoteTsKey, if (remoteRaw != null) 1L else 0L) ?: 0L
        }.getOrDefault(0L)

        return when {
            remoteRaw != null && (localRaw == null || remoteTs > localTs) -> {
                // Mirror newer SettingsActivity changes into local cache
                localPrefs.edit().putString(localKey, remoteRaw).putLong(localTsKey, remoteTs).apply()
                remoteRaw
            }
            localRaw != null -> {
                if (localTs > remoteTs || (localTs == remoteTs && localRaw != remoteRaw)) {
                    val pushTs = if (localTs <= 1L) System.currentTimeMillis() else localTs
                    if (pushTs != localTs) {
                        localPrefs.edit().putLong(localTsKey, pushTs).apply()
                    }
                    val prevPushed = lastSyncedBroadcastTs[kind] ?: -1L
                    if (prevPushed != pushTs) {
                        lastSyncedBroadcastTs[kind] = pushTs
                        broadcastStateToModule(context, kind, json = localRaw, updatedAt = pushTs)
                    }
                }
                localRaw
            }
            else -> remoteRaw
        }
    }

    fun loadSettings(context: Context): CompanionSettings {
        val raw = safeCall(context, CompanionProvider.METHOD_GET_SETTINGS)?.getString(CompanionProvider.KEY_JSON)
            ?: pickNewerJson(
                context = context,
                kind = CompanionProvider.KIND_SETTINGS,
                remoteKey = CompanionProvider.PREF_SETTINGS,
                remoteTsKey = CompanionProvider.PREF_SETTINGS_AT,
                localKey = "settings",
                localTsKey = "settings_at",
            )
        return CompanionSettings.fromJsonString(raw)
    }

    fun saveSettings(context: Context, settings: CompanionSettings) {
        val json = settings.toJsonString()
        val now = System.currentTimeMillis()
        if (context.packageName == CompanionProvider.MODULE_PACKAGE) {
            CompanionProvider.openModulePrefs(context)
                .edit()
                .putString(CompanionProvider.PREF_SETTINGS, json)
                .putLong(CompanionProvider.PREF_SETTINGS_AT, now)
                .commit()
            // Also push live to any already-running Google App process so toggles apply immediately
            runCatching {
                val push = Intent(CompanionProvider.ACTION_PUSH_SETTINGS).apply {
                    setPackage(CompanionProvider.GOOGLE_APP_PACKAGE)
                    putExtra(CompanionProvider.EXTRA_JSON, json)
                    putExtra(CompanionProvider.EXTRA_UPDATED_AT, now)
                }
                context.sendBroadcast(push)
            }
            return
        }
        context.getSharedPreferences(FALLBACK_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString("settings", json)
            .putLong("settings_at", now)
            .apply()
        val extras = Bundle().apply { putLong(CompanionProvider.KEY_TIMESTAMP, now) }
        val ok = safeCall(context, CompanionProvider.METHOD_SET_SETTINGS, json, extras) != null
        if (!ok) {
            broadcastStateToModule(context, CompanionProvider.KIND_SETTINGS, json = json, updatedAt = now)
        }
    }

    fun applyPushedSettingsFromModule(context: Context, json: String, updatedAt: Long): Boolean {
        val localPrefs = context.getSharedPreferences(FALLBACK_PREFS, Context.MODE_PRIVATE)
        val curTs = localPrefs.getLong("settings_at", 0L)
        if (updatedAt < curTs) return false
        localPrefs.edit()
            .putString("settings", json)
            .putLong("settings_at", updatedAt)
            .apply()
        return true
    }

    fun loadProjects(context: Context): ProjectStoreState {
        val raw = safeCall(context, CompanionProvider.METHOD_GET_PROJECTS)?.getString(CompanionProvider.KEY_JSON)
            ?: pickNewerJson(
                context = context,
                kind = CompanionProvider.KIND_PROJECTS,
                remoteKey = CompanionProvider.PREF_PROJECTS,
                remoteTsKey = CompanionProvider.PREF_PROJECTS_AT,
                localKey = "projects",
                localTsKey = "projects_at",
            )
        return ProjectStoreState.fromJsonString(raw)
    }

    fun saveProjects(context: Context, state: ProjectStoreState) {
        val json = state.toJsonString()
        val now = System.currentTimeMillis()
        context.getSharedPreferences(FALLBACK_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString("projects", json)
            .putLong("projects_at", now)
            .apply()
        val extras = Bundle().apply { putLong(CompanionProvider.KEY_TIMESTAMP, now) }
        val ok = safeCall(context, CompanionProvider.METHOD_SET_PROJECTS, json, extras) != null
        if (!ok) {
            broadcastStateToModule(context, CompanionProvider.KIND_PROJECTS, json = json, updatedAt = now)
        }
    }

    fun loadQuota(context: Context): QuotaSnapshot? {
        val raw = safeCall(context, CompanionProvider.METHOD_GET_QUOTA)?.getString(CompanionProvider.KEY_JSON)
            ?: pickNewerJson(
                context = context,
                kind = CompanionProvider.KIND_QUOTA,
                remoteKey = CompanionProvider.PREF_QUOTA,
                remoteTsKey = CompanionProvider.PREF_QUOTA_AT,
                localKey = "quota",
                localTsKey = "quota_at",
            )
        return QuotaSnapshot.fromJsonString(raw)
    }

    fun saveQuota(context: Context, snapshot: QuotaSnapshot) {
        val json = snapshot.toJsonString()
        val now = System.currentTimeMillis()
        context.getSharedPreferences(FALLBACK_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString("quota", json)
            .putLong("quota_at", now)
            .apply()
        val extras = Bundle().apply { putLong(CompanionProvider.KEY_TIMESTAMP, now) }
        val ok = safeCall(context, CompanionProvider.METHOD_SET_QUOTA, json, extras) != null
        if (!ok) {
            broadcastStateToModule(context, CompanionProvider.KIND_QUOTA, json = json, updatedAt = now)
        }
    }

    fun recordHeartbeat(context: Context, processName: String) {
        val now = System.currentTimeMillis()
        if (now - lastHeartbeatAtMs < 60_000L) return
        lastHeartbeatAtMs = now
        val ok = safeCall(context, CompanionProvider.METHOD_HEARTBEAT, processName) != null
        if (!ok) {
            broadcastStateToModule(
                context,
                CompanionProvider.KIND_HEARTBEAT,
                updatedAt = now,
                processName = processName,
            )
        }
    }

    fun getHeartbeatStatus(context: Context): Pair<Long, String> {
        val b = safeCall(context, CompanionProvider.METHOD_GET_STATUS)
        val ts = b?.getLong(CompanionProvider.KEY_TIMESTAMP, 0L) ?: 0L
        val proc = b?.getString(CompanionProvider.KEY_PROCESS, "").orEmpty()
        return ts to proc
    }
}
