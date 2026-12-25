package dev.nonlog.geminicompanion.storage

import dev.nonlog.geminicompanion.model.CompanionSettings
import dev.nonlog.geminicompanion.model.ProjectStoreState
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Base64

data class WebDavSyncResult(
    val ok: Boolean,
    val message: String,
    val mergedState: ProjectStoreState? = null,
)

object WebDavSyncClient {
    fun buildTargetUrl(baseUrl: String, remotePath: String, accountKey: String = ""): String {
        val cleanBase = baseUrl.trim().trimEnd('/')
        if (cleanBase.isEmpty()) return ""
        val rawPath = remotePath.trim().trimStart('/').ifEmpty { "gemini-projects.json" }
        val cleanAcct = sanitizeAccountSlug(accountKey)
        val finalPath = if (cleanAcct.isEmpty()) {
            rawPath
        } else {
            val dotIdx = rawPath.lastIndexOf('.')
            if (dotIdx > 0) {
                "${rawPath.substring(0, dotIdx)}.$cleanAcct${rawPath.substring(dotIdx)}"
            } else {
                "$rawPath.$cleanAcct"
            }
        }
        return "$cleanBase/$finalPath"
    }

    fun sanitizeAccountSlug(accountKey: String): String {
        val clean = accountKey.trim().lowercase(java.util.Locale.US)
        if (clean.isEmpty()) return ""
        return clean.replace(Regex("[^a-z0-9._-]"), "_")
    }

    fun buildBasicAuthHeader(username: String, password: String): String? {
        if (username.isEmpty() && password.isEmpty()) return null
        val raw = "$username:$password".toByteArray(StandardCharsets.UTF_8)
        val encoded = Base64.getEncoder().encodeToString(raw)
        return "Basic $encoded"
    }

    /**
     * Bi-directional merge sync:
     * 1. GET remote JSON (404 treated as empty)
     * 2. Merge remote projects into local state
     * 3. PUT merged JSON back to WebDAV
     */
    fun sync(settings: CompanionSettings, local: ProjectStoreState, accountKey: String = ""): WebDavSyncResult {
        val targetUrl = buildTargetUrl(settings.webdavUrl, settings.webdavPath, accountKey)
        if (targetUrl.isEmpty()) {
            return WebDavSyncResult(ok = false, message = "WebDAV URL is empty")
        }
        val auth = buildBasicAuthHeader(settings.webdavUsername, settings.webdavPassword)

        return try {
            var remoteState: ProjectStoreState? = null
            val getConn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 12_000
                setRequestProperty("Accept", "application/json")
                if (auth != null) setRequestProperty("Authorization", auth)
            }
            try {
                val code = getConn.responseCode
                when {
                    code in 200..299 -> {
                        val body = getConn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                        if (body.isNotBlank()) {
                            remoteState = ProjectStoreState.fromJsonString(body)
                        }
                    }
                    code == 404 -> remoteState = null
                    else -> return WebDavSyncResult(ok = false, message = "GET failed (HTTP $code)")
                }
            } finally {
                getConn.disconnect()
            }

            val remote = remoteState
            val merged = if (remote != null && (remote.projects.isNotEmpty() || remote.deletedProjects.isNotEmpty() || remote.removedChats.isNotEmpty())) {
                local.mergeFrom(remote)
            } else {
                local
            }

            // Skip redundant PUT when remote already matches merged state (e.g., fresh device pull or no-op sync)
            val needsPut = remote == null || merged.toJsonString(0) != remote.toJsonString(0)
            if (needsPut) {
                val payload = merged.toJsonString(2).toByteArray(StandardCharsets.UTF_8)
                val putConn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "PUT"
                    doOutput = true
                    connectTimeout = 10_000
                    readTimeout = 12_000
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    if (auth != null) setRequestProperty("Authorization", auth)
                }
                try {
                    putConn.outputStream.use { it.write(payload) }
                    val putCode = putConn.responseCode
                    if (putCode !in 200..299) {
                        return WebDavSyncResult(ok = false, message = "PUT failed (HTTP $putCode)")
                    }
                } finally {
                    putConn.disconnect()
                }
            }

            WebDavSyncResult(
                ok = true,
                message = "Synced ${merged.projects.size} projects",
                mergedState = merged,
            )
        } catch (t: Throwable) {
            WebDavSyncResult(ok = false, message = t.message ?: t.javaClass.simpleName)
        }
    }
}
