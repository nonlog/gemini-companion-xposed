package dev.nonlog.geminicompanion.storage

import dev.nonlog.geminicompanion.model.CompanionSettings
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

object AiAutoRenameClient {
    const val DEFAULT_MODEL = CompanionSettings.DEFAULT_AUTO_RENAME_MODEL
    const val DEFAULT_GEMINI_API_BASE = "https://generativelanguage.googleapis.com"

    enum class ApiMode { GEMINI, OPENAI }

    data class Endpoint(
        val mode: ApiMode,
        val url: String,
        val model: String,
    )

    data class RenameResult(
        val ok: Boolean,
        val title: String = "",
        val error: String = "",
    )

    private val GENERIC_TITLE_REGEX = Regex(
        "^(?:new chat|untitled|untitled chat|gemini|google gemini|gemini conversation|新对话|未命名对话|未命名|chat\\s+[a-f0-9]{4,}|对话\\s+[a-f0-9]{4,})$",
        RegexOption.IGNORE_CASE,
    )
    private val LEADING_MENTION_REGEX = Regex("^(?:@(?:Executor|Gemini\\s+Dev|[A-Za-z0-9_.-]+)\\s*)+", RegexOption.IGNORE_CASE)
    private val MENTION_LEAK_REGEX = Regex("(?:^|\\s)@(?:Executor|Gemini\\s+Dev)\\b", RegexOption.IGNORE_CASE)
    private val URL_REGEX = Regex("https?://", RegexOption.IGNORE_CASE)
    private val TRAILING_ELLIPSIS_REGEX = Regex("(?:\\.\\.\\.|…)+$")
    private val NON_ALNUM_REGEX = Regex("[\\s\\p{P}\\p{S}]+")
    private val THINK_TAG_REGEX = Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE)
    private val TITLE_PREFIX_REGEX = Regex("^(?:title|标题|会话标题)\\s*[:：]\\s*", RegexOption.IGNORE_CASE)
    private val LEADING_JUNK_REGEX = Regex("^[\"'`「『《【*#>\\-–—\\s]+")
    private val TRAILING_JUNK_REGEX = Regex("[\"'`」』》】*\\s。．.!?！？]+$")

    fun normalizeCompareText(raw: String?): String =
        raw.orEmpty()
            .replace(Regex("[\u200B-\u200D\uFEFF]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()

    fun stripLeadingMentions(raw: String?): String =
        normalizeCompareText(raw).replace(LEADING_MENTION_REGEX, "").trim()

    fun compactCompareChars(raw: String?): String =
        normalizeCompareText(raw)
            .replace(TRAILING_ELLIPSIS_REGEX, "")
            .replace(NON_ALNUM_REGEX, "")
            .lowercase(Locale.US)

    fun shouldAutoRenameTitle(title: String?, firstPrompt: String?): Boolean {
        val cleanTitle = normalizeCompareText(title)
        val cleanPrompt = normalizeCompareText(firstPrompt)

        if (cleanTitle.isEmpty()) return cleanPrompt.length >= 4
        if (GENERIC_TITLE_REGEX.matches(cleanTitle)) return true
        if (MENTION_LEAK_REGEX.containsMatchIn(cleanTitle) || URL_REGEX.containsMatchIn(cleanTitle)) return true

        if (cleanPrompt.length < 4) return false

        val titleStripped = cleanTitle.replace(TRAILING_ELLIPSIS_REGEX, "").trim()
        val titleCompact = compactCompareChars(titleStripped)
        if (titleCompact.length < 4) return false

        val candidates = listOf(
            compactCompareChars(cleanPrompt),
            compactCompareChars(stripLeadingMentions(cleanPrompt)),
        ).filter { it.length >= 4 }.distinct()

        for (cand in candidates) {
            if (cand.startsWith(titleCompact) && (titleCompact.length >= 6 || titleCompact == cand)) {
                return true
            }
            if (titleCompact.startsWith(cand) && cand.length >= 8) {
                return true
            }
            if (TRAILING_ELLIPSIS_REGEX.containsMatchIn(cleanTitle) && titleCompact.length >= 10) {
                val prefixLen = minOf(12, titleCompact.length, cand.length)
                if (cand.substring(0, prefixLen) == titleCompact.substring(0, prefixLen)) {
                    return true
                }
            }
        }
        return false
    }

    fun resolveEndpoint(apiUrl: String?, model: String?, apiKey: String?): Endpoint {
        val cleanModel = model.orEmpty().trim().ifEmpty { DEFAULT_MODEL }
        val cleanKey = apiKey.orEmpty().trim()
        val rawUrl = apiUrl.orEmpty().trim()
        val encodedModel = URLEncoder.encode(cleanModel, "UTF-8")

        val isGemini = rawUrl.isEmpty() ||
            rawUrl.contains("generativelanguage.googleapis.com", ignoreCase = true) ||
            rawUrl.contains(":generateContent", ignoreCase = true) ||
            rawUrl.contains("/v1beta/models", ignoreCase = true)

        if (isGemini) {
            var url = rawUrl.ifEmpty { DEFAULT_GEMINI_API_BASE }
            if (!url.contains(":generateContent", ignoreCase = true)) {
                url = url.trimEnd('/')
                url = when {
                    url.endsWith("/models", ignoreCase = true) -> "$url/$encodedModel:generateContent"
                    Regex("/v1(?:beta)?$", RegexOption.IGNORE_CASE).containsMatchIn(url) -> "$url/models/$encodedModel:generateContent"
                    else -> "$url/v1beta/models/$encodedModel:generateContent"
                }
            }
            if (cleanKey.isNotEmpty() && !Regex("[?&]key=").containsMatchIn(url)) {
                val sep = if (url.contains('?')) '&' else '?'
                url += "${sep}key=${URLEncoder.encode(cleanKey, "UTF-8")}"
            }
            return Endpoint(ApiMode.GEMINI, url, cleanModel)
        }

        var url = rawUrl.trimEnd('/')
        if (!url.endsWith("/chat/completions", ignoreCase = true)) {
            url = if (url.endsWith("/v1", ignoreCase = true)) {
                "$url/chat/completions"
            } else {
                "$url/v1/chat/completions"
            }
        }
        return Endpoint(ApiMode.OPENAI, url, cleanModel)
    }

    fun sanitizeGeneratedTitle(raw: String?): String {
        val stripped = raw.orEmpty().trim().replace(THINK_TAG_REGEX, "").trim()
        if (stripped.isEmpty()) return ""
        val firstLine = stripped.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
        var clean = firstLine
            .replace(TITLE_PREFIX_REGEX, "")
            .replace(LEADING_JUNK_REGEX, "")
            .replace(TRAILING_JUNK_REGEX, "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (clean.length > 50) {
            clean = clean.substring(0, 50).trim()
        }
        return clean
    }

    fun generateTitle(
        settings: CompanionSettings,
        firstPrompt: String,
        firstReply: String = "",
    ): RenameResult {
        val cleanKey = settings.autoRenameApiKey.trim()
        if (cleanKey.isEmpty()) {
            return RenameResult(ok = false, error = "API Key is empty")
        }
        val cleanPrompt = normalizeCompareText(firstPrompt).take(600)
        val cleanReply = normalizeCompareText(firstReply).take(400)
        if (cleanPrompt.isEmpty()) {
            return RenameResult(ok = false, error = "Prompt is empty")
        }

        val endpoint = resolveEndpoint(
            apiUrl = settings.autoRenameApiUrl,
            model = settings.normalizedAutoRenameModel,
            apiKey = cleanKey,
        )

        val systemPrompt =
            "Generate a concise, clear conversation title summarizing the topic. " +
                "Match the language of the user message (Chinese <= 16 chars, English <= 6 words). " +
                "Output ONLY the title text — no quotes, no markdown, no prefixes, no trailing punctuation."
        val userContent = if (cleanReply.isNotEmpty()) {
            "User message:\n$cleanPrompt\n\nAssistant reply snippet:\n$cleanReply"
        } else {
            "User message:\n$cleanPrompt"
        }

        val payload = if (endpoint.mode == ApiMode.GEMINI) {
            JSONObject().apply {
                put("systemInstruction", JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
                })
                put("contents", JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().put("text", userContent)))
                }))
                put("generationConfig", JSONObject().apply {
                    put("temperature", 0.2)
                    put("maxOutputTokens", 48)
                })
            }
        } else {
            JSONObject().apply {
                put("model", endpoint.model)
                put("messages", JSONArray().apply {
                    put(JSONObject().put("role", "system").put("content", systemPrompt))
                    put(JSONObject().put("role", "user").put("content", userContent))
                })
                put("temperature", 0.2)
                put("max_tokens", 48)
            }
        }

        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(endpoint.url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 12_000
                readTimeout = 15_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                if (endpoint.mode == ApiMode.OPENAI) {
                    setRequestProperty("Authorization", "Bearer $cleanKey")
                }
            }
            conn.outputStream.use { os ->
                os.write(payload.toString().toByteArray(Charsets.UTF_8))
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.let { s ->
                BufferedReader(InputStreamReader(s, Charsets.UTF_8)).use { it.readText() }
            }.orEmpty()
            if (code !in 200..299) {
                return RenameResult(ok = false, error = "HTTP $code: ${body.take(140)}")
            }
            val json = JSONObject(body)
            val rawTitle = if (endpoint.mode == ApiMode.GEMINI) {
                val parts = json.optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
                buildString {
                    if (parts != null) {
                        for (i in 0 until parts.length()) {
                            append(parts.optJSONObject(i)?.optString("text", "").orEmpty())
                        }
                    }
                }
            } else {
                val choice = json.optJSONArray("choices")?.optJSONObject(0)
                choice?.optJSONObject("message")?.optString("content", "").orEmpty()
                    .ifEmpty { choice?.optString("text", "").orEmpty() }
            }
            val clean = sanitizeGeneratedTitle(rawTitle)
            if (clean.isEmpty()) {
                RenameResult(ok = false, error = "Empty title returned by model")
            } else {
                RenameResult(ok = true, title = clean)
            }
        } catch (t: Throwable) {
            RenameResult(ok = false, error = t.message ?: t.javaClass.simpleName)
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}
