package dev.nonlog.geminicompanion.model

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

object ProjectPalette {
    val COLORS = listOf(
        "#4c8df6", // Blue
        "#34a853", // Green
        "#fbbc04", // Amber
        "#ea4335", // Coral Red
        "#a142f4", // Purple
        "#24c1e0", // Cyan
        "#f538a0", // Pink
        "#8e918f", // Neutral Slate
    )

    fun pick(color: String?, fallbackIndex: Int = 0): String {
        val norm = color?.trim()?.lowercase(Locale.US)
        if (norm != null && COLORS.contains(norm)) return norm
        return COLORS[Math.floorMod(fallbackIndex, COLORS.size)]
    }
}

data class ProjectChatItem(
    val convId: String,
    val href: String,
    val title: String,
    val addedAt: Long,
)

data class ProjectFolder(
    val id: String,
    val name: String,
    val color: String,
    val collapsed: Boolean = false,
    val items: List<ProjectChatItem> = emptyList(),
    val iconId: Int = 1,
    val icon: String = "",
)

data class ProjectStoreState(
    val version: Int = 1,
    val sectionCollapsed: Boolean = false,
    val projects: List<ProjectFolder> = emptyList(),
) {
    fun toJsonString(indent: Int = 0): String {
        val root = JSONObject()
        root.put("version", version)
        root.put("sectionCollapsed", sectionCollapsed)
        val arr = JSONArray()
        for (p in projects) {
            val po = JSONObject()
            po.put("id", p.id)
            po.put("name", p.name)
            po.put("color", p.color)
            po.put("collapsed", p.collapsed)
            if (p.iconId != 1) po.put("iconId", p.iconId)
            if (p.icon.isNotBlank()) po.put("icon", p.icon)
            val itemsArr = JSONArray()
            for (it in p.items) {
                val io = JSONObject()
                io.put("convId", it.convId)
                io.put("href", it.href)
                io.put("title", it.title)
                io.put("addedAt", it.addedAt)
                itemsArr.put(io)
            }
            po.put("items", itemsArr)
            arr.put(po)
        }
        root.put("projects", arr)
        return if (indent > 0) root.toString(indent) else root.toString()
    }

    fun findProjectForChat(convId: String? = null, title: String? = null): ProjectFolder? {
        val normId = normalizeConvId(convId)
        val normTitle = title?.trim()?.lowercase(Locale.US).orEmpty()
        if (normId.isNotEmpty()) {
            projects.firstOrNull { p -> p.items.any { it.convId == normId } }?.let { return it }
        }
        if (normTitle.isNotEmpty()) {
            projects.firstOrNull { p -> p.items.any { it.title.trim().lowercase(Locale.US) == normTitle } }?.let { return it }
        }
        return null
    }

    fun createProject(name: String, color: String? = null, iconId: Int = 1, icon: String = ""): Pair<ProjectStoreState, ProjectFolder?> {
        val clean = name.trim().take(60)
        if (clean.isEmpty()) return this to null
        val spec = ProjectIconCatalog.specFor(icon, iconId)
        val folder = ProjectFolder(
            id = "proj_${System.currentTimeMillis().toString(36)}_${UUID.randomUUID().toString().take(4)}",
            name = clean,
            color = ProjectPalette.pick(color, projects.size),
            collapsed = false,
            items = emptyList(),
            iconId = spec.fallbackGtanId.coerceIn(1, 19),
            icon = spec.key,
        )
        return copy(sectionCollapsed = false, projects = projects + folder) to folder
    }

    fun updateProject(
        projectId: String,
        name: String? = null,
        color: String? = null,
        collapsed: Boolean? = null,
        iconId: Int? = null,
        icon: String? = null,
    ): ProjectStoreState {
        return copy(
            projects = projects.map { p ->
                if (p.id != projectId) p
                else {
                    val nextSpec = if (icon != null || iconId != null) {
                        ProjectIconCatalog.specFor(icon ?: p.icon, iconId ?: p.iconId)
                    } else null
                    p.copy(
                        name = name?.trim()?.take(60)?.takeIf { it.isNotEmpty() } ?: p.name,
                        color = if (color != null) ProjectPalette.pick(color) else p.color,
                        collapsed = collapsed ?: p.collapsed,
                        iconId = nextSpec?.fallbackGtanId?.coerceIn(1, 19) ?: p.iconId,
                        icon = nextSpec?.key ?: p.icon,
                    )
                }
            }
        )
    }

    fun deleteProject(projectId: String): ProjectStoreState {
        return copy(projects = projects.filterNot { it.id == projectId })
    }

    fun assignChat(projectId: String, convId: String?, title: String, nowMs: Long = System.currentTimeMillis()): ProjectStoreState {
        val cleanTitle = title.trim().take(120)
        val normId = normalizeConvId(convId).ifEmpty {
            if (cleanTitle.isEmpty()) return this
            "title:${cleanTitle.lowercase(Locale.US).hashCode().toUInt().toString(16)}"
        }
        val finalTitle = cleanTitle.ifEmpty { "Chat ${normId.take(6)}" }
        val href = if (normId.startsWith("title:")) "/app" else "/app/$normId"
        val newItem = ProjectChatItem(convId = normId, href = href, title = finalTitle, addedAt = nowMs)

        // Move semantics: remove from all projects first (matching both convId and title key)
        val normTitleLower = finalTitle.lowercase(Locale.US)
        val updated = projects.map { p ->
            val filtered = p.items.filterNot {
                it.convId == normId || (normId.startsWith("title:") && it.title.trim().lowercase(Locale.US) == normTitleLower)
            }
            if (p.id == projectId) {
                p.copy(collapsed = false, items = listOf(newItem) + filtered)
            } else {
                p.copy(items = filtered)
            }
        }
        return copy(sectionCollapsed = false, projects = updated)
    }

    fun removeChat(convId: String? = null, title: String? = null): ProjectStoreState {
        val normId = normalizeConvId(convId)
        val normTitle = title?.trim()?.lowercase(Locale.US).orEmpty()
        return copy(
            projects = projects.map { p ->
                p.copy(
                    items = p.items.filterNot {
                        (normId.isNotEmpty() && it.convId == normId) ||
                            (normTitle.isNotEmpty() && it.title.trim().lowercase(Locale.US) == normTitle)
                    }
                )
            }
        )
    }

    fun mergeFrom(incoming: ProjectStoreState): ProjectStoreState {
        val mutable = projects.toMutableList()
        for (inc in incoming.projects) {
            val idx = mutable.indexOfFirst { it.name.equals(inc.name, ignoreCase = true) }
            if (idx >= 0) {
                val cur = mutable[idx]
                val existingIds = cur.items.map { it.convId }.toMutableSet()
                val mergedItems = cur.items.toMutableList()
                for (it in inc.items) {
                    if (existingIds.add(it.convId)) mergedItems.add(it)
                }
                mutable[idx] = cur.copy(
                    items = mergedItems,
                    icon = cur.icon.ifBlank { inc.icon },
                    iconId = if (cur.iconId != 1) cur.iconId else inc.iconId,
                )
            } else {
                mutable.add(inc)
            }
        }
        return copy(projects = mutable)
    }

    companion object {
        private val APP_PATH_RE = Regex("""/app/([A-Za-z0-9_-]+)""")

        fun normalizeConvId(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            val trimmed = raw.trim()
            if (trimmed.startsWith("title:")) return trimmed
            val m = APP_PATH_RE.find(trimmed)
            val id = (m?.groupValues?.get(1) ?: trimmed.removePrefix("app:").removePrefix("c_")).trim()
            if (id.isEmpty() || id == "draft" || id == "new") return ""
            return id
        }

        fun fromJsonString(raw: String?): ProjectStoreState {
            if (raw.isNullOrBlank()) return ProjectStoreState()
            return try {
                val obj = JSONObject(raw)
                val secCollapsed = obj.optBoolean("sectionCollapsed", false)
                val arr = obj.optJSONArray("projects") ?: return ProjectStoreState(sectionCollapsed = secCollapsed)
                val seenProjIds = mutableSetOf<String>()
                val folders = mutableListOf<ProjectFolder>()
                for (i in 0 until arr.length()) {
                    val po = arr.optJSONObject(i) ?: continue
                    val name = po.optString("name", "").trim().take(60)
                    if (name.isEmpty()) continue
                    var id = po.optString("id", "").trim()
                    if (id.isEmpty() || !seenProjIds.add(id)) {
                        id = "proj_${i}_${UUID.randomUUID().toString().take(6)}"
                        seenProjIds.add(id)
                    }
                    val color = ProjectPalette.pick(po.optString("color", ""), i)
                    val collapsed = po.optBoolean("collapsed", false)
                    val rawIcon = po.optString("icon", "").trim()
                    val rawIconId = po.optInt("iconId", 1).coerceIn(1, 19)
                    val spec = ProjectIconCatalog.specFor(rawIcon, rawIconId)
                    val icon = spec.key
                    val iconId = spec.fallbackGtanId.coerceIn(1, 19)
                    val itemsArr = po.optJSONArray("items")
                    val items = mutableListOf<ProjectChatItem>()
                    val seenConvs = mutableSetOf<String>()
                    if (itemsArr != null) {
                        for (j in 0 until itemsArr.length()) {
                            val io = itemsArr.optJSONObject(j) ?: continue
                            val cid = normalizeConvId(io.optString("convId", "").ifEmpty { io.optString("href", "") })
                            if (cid.isEmpty() || !seenConvs.add(cid)) continue
                            val title = io.optString("title", "").trim().take(120).ifEmpty { "Chat ${cid.take(6)}" }
                            val href = io.optString("href", "").ifEmpty { if (cid.startsWith("title:")) "/app" else "/app/$cid" }
                            val addedAt = io.optLong("addedAt", System.currentTimeMillis())
                            items.add(ProjectChatItem(cid, href, title, addedAt))
                        }
                    }
                    folders.add(ProjectFolder(id, name, color, collapsed, items, iconId, icon))
                }
                ProjectStoreState(version = 1, sectionCollapsed = secCollapsed, projects = folders)
            } catch (_: Throwable) {
                ProjectStoreState()
            }
        }
    }
}
