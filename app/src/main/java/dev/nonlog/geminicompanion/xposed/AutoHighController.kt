package dev.nonlog.geminicompanion.xposed

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.View
import dev.nonlog.geminicompanion.model.CompanionSettings
import java.util.Locale

class AutoHighController(
    private val activity: Activity,
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
) {
    private val doneScopes = HashSet<String>()
    private val attempts = HashMap<String, Int>()
    private var inFlight = false
    private var lastAttemptAt = 0L

    fun detectWorkspaceMode(rootNodes: List<UiNodeSnapshot>): String {
        // 1. New chat page segmented toggle (Chat vs Task)
        val taskTab = rootNodes.firstOrNull {
            it.text.equals("Task", ignoreCase = true) || it.text == "任务"
        }
        val chatTab = rootNodes.firstOrNull {
            it.text.equals("Chat", ignoreCase = true) || it.text == "对话" || it.text == "聊天"
        }
        if (taskTab != null && chatTab != null) {
            if (taskTab.selected || taskTab.checked) return "task"
            if (chatTab.selected || chatTab.checked) return "chat"
        }

        // 2. Existing Task conversation header pills (Complete / Running / Computer)
        val hasTaskHeaderPill = rootNodes.any { n ->
            n.bounds.top < 420 && (
                n.text.equals("Complete", ignoreCase = true) ||
                    n.text.equals("Completed", ignoreCase = true) ||
                    n.text.equals("Running", ignoreCase = true) ||
                    n.text.equals("In progress", ignoreCase = true) ||
                    n.text.equals("Computer", ignoreCase = true) ||
                    n.text == "已完成" || n.text == "运行中"
                )
        }
        if (hasTaskHeaderPill) return "task"
        return "chat"
    }

    fun maybeEnsureHigh(decorView: View, settings: CompanionSettings, drawerVisible: Boolean) {
        if (!settings.enabled || !settings.autoHighEnabled || drawerVisible || inFlight) return
        val now = System.currentTimeMillis()
        if (now - lastAttemptAt < 1800L) return

        val toolbar = UiNodeInspector.findViewByResourceName(decorView, "assistant_robin_chat_compose_toolbar")
            ?: return
        val toolbarNodes = UiNodeInspector.collectNodes(toolbar, maxNodes = 60)
        val modelNode = toolbarNodes.firstOrNull { n ->
            val t = n.text.trim()
            t.startsWith("Gemini", ignoreCase = true) ||
                Regex("""^(?:Auto|Hydrogen|Neon|Carbon)\b""", RegexOption.IGNORE_CASE).containsMatchIn(t)
        } ?: return

        val modelText = modelNode.text.trim()
        val lower = modelText.lowercase(Locale.US)
        if (lower.contains("auto") || lower.contains("自动")) return
        if (Regex("""\bhigh\b|高""").containsMatchIn(lower)) {
            doneScopes.add(modelText)
            return
        }

        // Verify we are NOT in Task mode and NOT currently streaming
        val allNodes = UiNodeInspector.collectNodes(decorView, maxNodes = 180)
        val streaming = allNodes.any { it.contentDesc.contains("Stop generating", ignoreCase = true) }
        if (streaming) return
        if (detectWorkspaceMode(allNodes) == "task") return

        val modelBase = modelText.replace(Regex("""\b(?:low|medium|high)\b""", RegexOption.IGNORE_CASE), "").trim()
        val scopeKey = "chat::$modelBase"
        if (doneScopes.contains(scopeKey)) return
        val tries = attempts[scopeKey] ?: 0
        if (tries >= 2) return

        attempts[scopeKey] = tries + 1
        lastAttemptAt = now
        inFlight = true

        val opened = modelNode.performClick()
        if (!opened) {
            inFlight = false
            return
        }

        // Wait for Compose popup window to render, then find Thinking level -> High
        mainHandler.postDelayed({
            try {
                val popupRoots = UiNodeInspector.getAllRootViews().filter { it !== decorView && it.visibility == View.VISIBLE }
                val popupNodes = popupRoots.flatMap { UiNodeInspector.collectNodes(it, maxNodes = 160) }

                val directHigh = popupNodes.firstOrNull { n ->
                    Regex("""^(?:high|高)(?:\b|\s|$)""", RegexOption.IGNORE_CASE).containsMatchIn(n.text.trim())
                }
                if (directHigh != null) {
                    if (directHigh.performClick()) {
                        doneScopes.add(scopeKey)
                    }
                    inFlight = false
                    return@postDelayed
                }

                val thinkingTrigger = popupNodes.firstOrNull { n ->
                    n.text.contains("Thinking level", ignoreCase = true) || n.text.contains("思考", ignoreCase = true)
                }
                if (thinkingTrigger != null && thinkingTrigger.performClick()) {
                    mainHandler.postDelayed({
                        try {
                            val subRoots = UiNodeInspector.getAllRootViews().filter { it !== decorView && it.visibility == View.VISIBLE }
                            val subNodes = subRoots.flatMap { UiNodeInspector.collectNodes(it, maxNodes = 160) }
                            val subHigh = subNodes.firstOrNull { n ->
                                Regex("""^(?:high|高)(?:\b|\s|$)""", RegexOption.IGNORE_CASE).containsMatchIn(n.text.trim())
                            }
                            if (subHigh != null && subHigh.performClick()) {
                                doneScopes.add(scopeKey)
                            }
                        } finally {
                            inFlight = false
                        }
                    }, 260L)
                } else {
                    // Popup has no Thinking level option (e.g., Task mode or account without thinking selector)
                    doneScopes.add(scopeKey)
                    runCatching { activity.onBackPressed() }
                    inFlight = false
                }
            } catch (_: Throwable) {
                inFlight = false
            }
        }, 320L)
    }
}
