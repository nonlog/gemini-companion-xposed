package dev.nonlog.geminicompanion.xposed

import android.graphics.Rect
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import java.util.Locale

data class UiNodeSnapshot(
    val text: String,
    val contentDesc: String,
    val bounds: Rect,
    val clickable: Boolean,
    val selected: Boolean,
    val checked: Boolean,
    val viewRef: View?,
    val a11yNode: AccessibilityNodeInfo?,
) {
    val label: String get() = text.ifBlank { contentDesc }

    fun performClick(): Boolean {
        if (a11yNode != null) {
            var cur: AccessibilityNodeInfo? = a11yNode
            for (depth in 0..4) {
                if (cur == null) break
                if (cur.isClickable) {
                    val ok = runCatching { cur.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
                    if (ok) return true
                }
                cur = cur.parent
            }
        }
        if (viewRef != null) {
            var v: View? = viewRef
            for (depth in 0..4) {
                if (v == null) break
                if (v.isClickable) {
                    val ok = runCatching { v.performClick() }.getOrDefault(false)
                    if (ok) return true
                }
                v = v.parent as? View
            }
        }
        return false
    }
}

object UiNodeInspector {
    /**
     * Collects semantic nodes from both traditional Android Views and Jetpack Compose
     * (via AccessibilityNodeProvider on AndroidComposeView) without relying on obfuscated classes.
     */
    fun collectNodes(root: View?, maxNodes: Int = 350): List<UiNodeSnapshot> {
        if (root == null || root.visibility != View.VISIBLE) return emptyList()
        val out = ArrayList<UiNodeSnapshot>(64)
        val visitedA11y = HashSet<Int>()

        fun walkA11y(node: AccessibilityNodeInfo?, hostView: View?) {
            if (node == null || out.size >= maxNodes) return
            val key = System.identityHashCode(node)
            if (!visitedA11y.add(key)) return

            val r = Rect()
            runCatching { node.getBoundsInScreen(r) }
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            if ((text.isNotEmpty() || desc.isNotEmpty()) && r.width() > 0 && r.height() > 0) {
                out.add(
                    UiNodeSnapshot(
                        text = text,
                        contentDesc = desc,
                        bounds = r,
                        clickable = node.isClickable,
                        selected = node.isSelected,
                        checked = node.isChecked,
                        viewRef = hostView,
                        a11yNode = node,
                    )
                )
            }
            val count = runCatching { node.childCount }.getOrDefault(0)
            for (i in 0 until count) {
                if (out.size >= maxNodes) break
                val child = runCatching { node.getChild(i) }.getOrNull()
                if (child != null) walkA11y(child, hostView)
            }
        }

        fun walkView(v: View) {
            if (out.size >= maxNodes || v.visibility != View.VISIBLE) return
            val clsName = v.javaClass.name
            val isComposeHost = clsName.contains("AndroidComposeView") || clsName.contains("ComposeView")
            if (isComposeHost) {
                val rootNode = runCatching { v.createAccessibilityNodeInfo() }.getOrNull()
                if (rootNode != null) {
                    walkA11y(rootNode, v)
                }
            }

            if (v is TextView) {
                val t = v.text?.toString()?.trim().orEmpty()
                val d = v.contentDescription?.toString()?.trim().orEmpty()
                if (t.isNotEmpty() || d.isNotEmpty()) {
                    val r = Rect()
                    if (v.getGlobalVisibleRect(r) && r.width() > 0 && r.height() > 0) {
                        out.add(
                            UiNodeSnapshot(
                                text = t,
                                contentDesc = d,
                                bounds = r,
                                clickable = v.isClickable,
                                selected = v.isSelected,
                                checked = false,
                                viewRef = v,
                                a11yNode = null,
                            )
                        )
                    }
                }
            }

            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    if (out.size >= maxNodes) break
                    walkView(v.getChildAt(i))
                }
            }
        }

        runCatching { walkView(root) }
        return out
    }

    fun findViewByResourceName(root: View?, resName: String): View? {
        if (root == null) return null
        val id = root.resources.getIdentifier(resName, "id", root.context.packageName)
        if (id != 0) {
            root.findViewById<View>(id)?.let { return it }
        }
        return null
    }

    fun getAllRootViews(): List<View> {
        return try {
            val wmgClass = Class.forName("android.view.WindowManagerGlobal")
            val getInstance = wmgClass.getDeclaredMethod("getInstance")
            val wmg = getInstance.invoke(null)
            val viewsField = wmgClass.getDeclaredField("mViews")
            viewsField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            (viewsField.get(wmg) as? List<View>)?.toList().orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun extractSidebarChatTitles(drawerNodes: List<UiNodeSnapshot>): List<String> {
        val ignored = setOf(
            "gemini", "new chat", "library", "images", "scheduled", "daily brief",
            "more", "notebooks", "new notebook", "all", "chats", "tasks",
            "settings", "ultra", "pro", "search chats", "close sidebar",
            "filter chats", "in progress", "projects",
        )
        // Only take items below the "All" header (or middle Y band) and above the bottom profile footer
        val allHeaderY = drawerNodes.firstOrNull {
            it.text.equals("All", ignoreCase = true) ||
                it.text.equals("Chats", ignoreCase = true) ||
                it.text.equals("Tasks", ignoreCase = true)
        }?.bounds?.bottom ?: 0
        val settingsY = drawerNodes.firstOrNull {
            it.contentDesc.equals("Settings", ignoreCase = true) || it.text.equals("Settings", ignoreCase = true)
        }?.bounds?.top ?: Int.MAX_VALUE

        val seen = LinkedHashSet<String>()
        for (n in drawerNodes) {
            val t = n.text.trim()
            if (t.length < 2 || t.length > 120) continue
            if (ignored.contains(t.lowercase(Locale.US))) continue
            if (allHeaderY > 0 && n.bounds.top < allHeaderY) continue
            if (n.bounds.bottom > settingsY - 8) continue
            seen.add(t)
        }
        return seen.toList()
    }

    fun clickSidebarChatByTitle(drawerRoot: View?, title: String): Boolean {
        val target = title.trim()
        if (drawerRoot == null || target.isEmpty()) return false
        val nodes = collectNodes(drawerRoot, maxNodes = 400)
        val hit = nodes.firstOrNull { it.text.equals(target, ignoreCase = true) }
            ?: nodes.firstOrNull { it.text.contains(target, ignoreCase = true) || target.contains(it.text, ignoreCase = true) }
        return hit?.performClick() == true
    }

    fun performBundleAction(node: AccessibilityNodeInfo?, action: Int, args: Bundle? = null): Boolean {
        return runCatching { node?.performAction(action, args) == true }.getOrDefault(false)
    }
}
