package dev.nonlog.geminicompanion.xposed

import android.graphics.Rect
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import android.widget.TextView
import java.lang.reflect.Method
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
    val a11yProvider: AccessibilityNodeProvider? = null,
    val virtualNodeId: Int = AccessibilityNodeProvider.HOST_VIEW_ID,
    val clickableVirtualId: Int? = null,
) {
    val label: String get() = text.ifBlank { contentDesc }

    fun performClick(): Boolean {
        val provider = a11yProvider
        if (provider != null) {
            val targetId = clickableVirtualId ?: if (clickable) virtualNodeId else null
            if (targetId != null) {
                val ok = runCatching {
                    provider.performAction(targetId, AccessibilityNodeInfo.ACTION_CLICK, null)
                }.getOrDefault(false)
                if (ok) return true
            }
        }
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
    private val getChildIdMethod: Method? by lazy {
        runCatching {
            AccessibilityNodeInfo::class.java.getMethod("getChildId", Int::class.javaPrimitiveType)
        }.getOrNull()
    }

    private val getVirtualDescendantIdMethod: Method? by lazy {
        runCatching {
            AccessibilityNodeInfo::class.java.getMethod("getVirtualDescendantId", Long::class.javaPrimitiveType)
        }.getOrNull()
    }

    private fun extractVirtualId(childNodeId: Long): Int {
        val reflected = runCatching {
            getVirtualDescendantIdMethod?.invoke(null, childNodeId) as? Int
        }.getOrNull()
        return reflected ?: ((childNodeId ushr 32).toInt())
    }

    /**
     * Collects semantic nodes from both traditional Android Views and Jetpack Compose
     * (via AccessibilityNodeProvider on AndroidComposeView) without relying on obfuscated classes.
     */
    fun collectNodes(root: View?, maxNodes: Int = 350): List<UiNodeSnapshot> {
        if (root == null || root.visibility != View.VISIBLE) return emptyList()
        val out = ArrayList<UiNodeSnapshot>(64)
        val visitedVirtualIds = HashSet<Long>()

        fun walkProvider(
            provider: AccessibilityNodeProvider,
            hostView: View,
            virtualId: Int,
            inheritedClickableId: Int?,
            depth: Int,
        ) {
            if (depth > 32 || out.size >= maxNodes) return
            val visitKey = (System.identityHashCode(provider).toLong() shl 32) or (virtualId.toLong() and 0xFFFFFFFFL)
            if (!visitedVirtualIds.add(visitKey)) return

            val node = runCatching { provider.createAccessibilityNodeInfo(virtualId) }.getOrNull() ?: return
            val isClickable = runCatching { node.isClickable }.getOrDefault(false)
            val clickableId = if (isClickable) virtualId else inheritedClickableId

            val r = Rect()
            runCatching { node.getBoundsInScreen(r) }
            val text = runCatching { node.text?.toString()?.trim().orEmpty() }.getOrDefault("")
            val desc = runCatching { node.contentDescription?.toString()?.trim().orEmpty() }.getOrDefault("")
            if ((text.isNotEmpty() || desc.isNotEmpty()) && r.width() > 0 && r.height() > 0) {
                out.add(
                    UiNodeSnapshot(
                        text = text,
                        contentDesc = desc,
                        bounds = r,
                        clickable = isClickable,
                        selected = runCatching { node.isSelected }.getOrDefault(false),
                        checked = runCatching { node.isChecked }.getOrDefault(false),
                        viewRef = hostView,
                        a11yNode = node,
                        a11yProvider = provider,
                        virtualNodeId = virtualId,
                        clickableVirtualId = clickableId,
                    )
                )
            }

            val childCount = runCatching { node.childCount }.getOrDefault(0)
            val childIdGetter = getChildIdMethod
            if (childCount > 0 && childIdGetter != null) {
                for (i in 0 until childCount) {
                    if (out.size >= maxNodes) break
                    val rawId = runCatching { childIdGetter.invoke(node, i) as? Long }.getOrNull() ?: continue
                    val childVirtualId = extractVirtualId(rawId)
                    if (childVirtualId != virtualId) {
                        walkProvider(provider, hostView, childVirtualId, clickableId, depth + 1)
                    }
                }
            }
        }

        fun walkView(v: View) {
            if (out.size >= maxNodes || v.visibility != View.VISIBLE) return
            val provider = runCatching { v.accessibilityNodeProvider }.getOrNull()
            if (provider != null) {
                walkProvider(
                    provider = provider,
                    hostView = v,
                    virtualId = AccessibilityNodeProvider.HOST_VIEW_ID,
                    inheritedClickableId = null,
                    depth = 0,
                )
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
        val exact = nodes.firstOrNull {
            it.text.equals(target, ignoreCase = true) || it.contentDesc.equals(target, ignoreCase = true)
        }
        if (exact != null) return exact.performClick()

        val fuzzy = nodes.firstOrNull {
            it.text.length >= 2 && (
                it.text.contains(target, ignoreCase = true) ||
                    (target.length >= 4 && target.contains(it.text, ignoreCase = true))
                )
        }
        return fuzzy?.performClick() == true
    }

    data class SidebarSectionBounds(
        val notebooksTop: Int?,
        val notebooksBottom: Int?,
        val allHeaderTop: Int?,
        val headerBottom: Int,
        val footerTop: Int,
    )

    /**
     * Ultra-fast single-pass lookup used inside OnPreDrawListener (120fps) to lock the
     * inline Projects replacement 1:1 with the native Compose scroll without layout thrashing.
     */
    fun findSidebarSectionBounds(drawer: View?): SidebarSectionBounds? {
        if (drawer == null || drawer.visibility != View.VISIBLE) return null
        val nodes = collectNodes(drawer, maxNodes = 90)
        if (nodes.isEmpty()) return null

        var nbTop: Int? = null
        var nbBottom: Int? = null
        var allTop: Int? = null
        var headerBottom = 0
        var footerTop = Int.MAX_VALUE

        for (n in nodes) {
            val t = n.text
            val d = n.contentDesc
            if (t.equals("Gemini", ignoreCase = true) || d.equals("Search chats", ignoreCase = true) || d.equals("Close sidebar", ignoreCase = true)) {
                if (n.bounds.bottom > headerBottom) headerBottom = n.bounds.bottom
            } else if (d.equals("Settings", ignoreCase = true) || t.equals("Settings", ignoreCase = true) || t.equals("ULTRA", ignoreCase = true)) {
                if (n.bounds.top < footerTop) footerTop = n.bounds.top
            } else if (nbTop == null && (t.equals("Notebooks", ignoreCase = true) || t == "笔记本")) {
                nbTop = n.bounds.top
                nbBottom = n.bounds.bottom
            } else if (allTop == null && (t.equals("All", ignoreCase = true) || t.equals("Chats", ignoreCase = true) || t.equals("Tasks", ignoreCase = true) || t == "全部")) {
                allTop = n.bounds.top
            }
        }
        return SidebarSectionBounds(nbTop, nbBottom, allTop, headerBottom, footerTop)
    }

    fun performBundleAction(node: AccessibilityNodeInfo?, action: Int, args: Bundle? = null): Boolean {
        return runCatching { node?.performAction(action, args) == true }.getOrDefault(false)
    }
}
