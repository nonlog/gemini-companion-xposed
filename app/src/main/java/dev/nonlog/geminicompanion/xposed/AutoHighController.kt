package dev.nonlog.geminicompanion.xposed

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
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
        val targetLevel = settings.normalizedThinkingLevel
        if (!settings.enabled || targetLevel == CompanionSettings.LEVEL_OFF || drawerVisible || inFlight) return
        val now = System.currentTimeMillis()
        if (now - lastAttemptAt < 1800L) return

        val toolbar = UiNodeInspector.findViewByResourceName(decorView, "assistant_robin_chat_compose_toolbar")
            ?: return
        val toolbarNodes = UiNodeInspector.collectNodes(toolbar, maxNodes = 80)

        // Match model picker label in either text or contentDesc (handles split "Gemini" + "Neon" / "Pro")
        val modelNode = toolbarNodes.firstOrNull { n ->
            val t = n.label.trim()
            (n.clickable || n.clickableVirtualId != null) && (
                t.startsWith("Gemini", ignoreCase = true) ||
                    Regex("""^(?:Auto|Hydrogen|Neon|Carbon|Pro|Flash|Thinking)\b""", RegexOption.IGNORE_CASE).containsMatchIn(t)
                )
        } ?: toolbarNodes.firstOrNull { n ->
            val t = n.text.trim()
            t.startsWith("Gemini", ignoreCase = true) ||
                Regex("""^(?:Auto|Hydrogen|Neon|Carbon|Pro|Flash|Thinking)\b""", RegexOption.IGNORE_CASE).containsMatchIn(t)
        } ?: return

        val combinedModelText = toolbarNodes
            .filter { it.bounds.left >= modelNode.bounds.left - 80 && it.bounds.right <= modelNode.bounds.right + 280 }
            .map { it.label }
            .filter { it.isNotBlank() && !it.equals("Open sidebar", ignoreCase = true) }
            .distinct()
            .joinToString(" ")
            .trim()
            .ifBlank { modelNode.label.trim() }

        val targetRegex = if (targetLevel == CompanionSettings.LEVEL_MEDIUM) {
            Regex("""^(?:medium|中)(?:\b|\s|$)""", RegexOption.IGNORE_CASE)
        } else {
            Regex("""^(?:high|高)(?:\b|\s|$)""", RegexOption.IGNORE_CASE)
        }
        val alreadyRegex = if (targetLevel == CompanionSettings.LEVEL_MEDIUM) {
            Regex("""\bmedium\b|中""")
        } else {
            Regex("""\bhigh\b|高""")
        }

        val lower = combinedModelText.lowercase(Locale.US)
        if (lower.contains("auto") || lower.contains("自动")) return
        if (alreadyRegex.containsMatchIn(lower)) {
            doneScopes.add("$combinedModelText::$targetLevel")
            return
        }

        val allNodes = UiNodeInspector.collectNodes(decorView, maxNodes = 200)
        val streaming = allNodes.any { it.contentDesc.contains("Stop generating", ignoreCase = true) }
        if (streaming) return
        val mode = detectWorkspaceMode(allNodes)
        if (mode == "task") return

        val modelBase = combinedModelText.replace(Regex("""\b(?:low|medium|high)\b""", RegexOption.IGNORE_CASE), "").trim()
        val scopeKey = "chat::$modelBase::$targetLevel"
        if (doneScopes.contains(scopeKey)) return
        val tries = attempts[scopeKey] ?: 0
        if (tries >= 2) return

        attempts[scopeKey] = tries + 1
        lastAttemptAt = now
        inFlight = true

        Log.i("GeminiCompanion", "AutoThinking: opening model picker for '$combinedModelText' -> $targetLevel (mode=$mode)")
        val opened = modelNode.performClick()
        if (!opened) {
            Log.w("GeminiCompanion", "AutoThinking: performClick on modelNode failed")
            inFlight = false
            return
        }

        mainHandler.postDelayed({
            try {
                val popupRoots = UiNodeInspector.getAllRootViews().filter { it !== decorView && it.visibility == View.VISIBLE }
                val popupNodes = popupRoots.flatMap { UiNodeInspector.collectNodes(it, maxNodes = 200) }
                Log.i("GeminiCompanion", "AutoThinking: popupRoots=${popupRoots.size} nodes=${popupNodes.size}")

                val directOpt = popupNodes.firstOrNull { n ->
                    targetRegex.containsMatchIn(n.label.trim())
                }
                if (directOpt != null) {
                    if (directOpt.performClick()) {
                        Log.i("GeminiCompanion", "AutoThinking: selected direct $targetLevel option '${directOpt.label}'")
                        doneScopes.add(scopeKey)
                    }
                    inFlight = false
                    return@postDelayed
                }

                val thinkingTrigger = popupNodes.firstOrNull { n ->
                    n.label.contains("Thinking level", ignoreCase = true) ||
                        n.label.contains("Thinking", ignoreCase = true) ||
                        n.label.contains("思考", ignoreCase = true)
                }
                if (thinkingTrigger != null && thinkingTrigger.performClick()) {
                    mainHandler.postDelayed({
                        try {
                            val subRoots = UiNodeInspector.getAllRootViews().filter { it !== decorView && it.visibility == View.VISIBLE }
                            val subNodes = subRoots.flatMap { UiNodeInspector.collectNodes(it, maxNodes = 200) }
                            val subOpt = subNodes.firstOrNull { n ->
                                targetRegex.containsMatchIn(n.label.trim())
                            }
                            if (subOpt != null && subOpt.performClick()) {
                                Log.i("GeminiCompanion", "AutoThinking: selected sub-menu $targetLevel option '${subOpt.label}'")
                                doneScopes.add(scopeKey)
                            }
                        } finally {
                            inFlight = false
                        }
                    }, 300L)
                } else {
                    Log.i("GeminiCompanion", "AutoThinking: no Thinking level option found in popup; dismissing")
                    doneScopes.add(scopeKey)
                    dismissPopup()
                    inFlight = false
                }
            } catch (t: Throwable) {
                Log.w("GeminiCompanion", "AutoThinking error: ${t.message}")
                inFlight = false
            }
        }, 380L)
    }

    private fun dismissPopup() {
        runCatching {
            activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
            activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
        }
    }
}
