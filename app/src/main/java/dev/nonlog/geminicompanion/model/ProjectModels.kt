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
    val updatedAt: Long = 0L,
)

data class ProjectStoreState(
    val version: Int = 1,
    val sectionCollapsed: Boolean = false,
    val projects: List<ProjectFolder> = emptyList(),
    val updatedAt: Long = 0L,
    val deletedProjects: Map<String, Long> = emptyMap(),
    val removedChats: Map<String, Long> = emptyMap(),
) {
    fun toJsonString(indent: Int = 0): String {
        val root = JSONObject()
        root.put("version", version)
        root.put("sectionCollapsed", sectionCollapsed)
        if (updatedAt > 0L) root.put("updatedAt", updatedAt)
        if (deletedProjects.isNotEmpty()) {
            val delObj = JSONObject()
            for ((k, ts) in deletedProjects) {
                if (k.isNotBlank() && ts > 0L) delObj.put(k, ts)
            }
            root.put("deletedProjects", delObj)
        }
        if (removedChats.isNotEmpty()) {
            val remObj = JSONObject()
            for ((k, ts) in removedChats) {
                if (k.isNotBlank() && ts > 0L) remObj.put(k, ts)
            }
            root.put("removedChats", remObj)
        }
        val arr = JSONArray()
        for (p in projects) {
            val po = JSONObject()
            po.put("id", p.id)
            po.put("name", p.name)
            po.put("color", p.color)
            po.put("collapsed", p.collapsed)
            if (p.iconId != 1) po.put("iconId", p.iconId)
            if (p.icon.isNotBlank()) po.put("icon", p.icon)
            if (p.updatedAt > 0L) po.put("updatedAt", p.updatedAt)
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
        val now = System.currentTimeMillis()
        val spec = ProjectIconCatalog.specFor(icon, iconId)
        val folder = ProjectFolder(
            id = "proj_${now.toString(36)}_${UUID.randomUUID().toString().take(4)}",
            name = clean,
            color = ProjectPalette.pick(color, projects.size),
            collapsed = false,
            items = emptyList(),
            iconId = spec.fallbackGtanId.coerceIn(1, 19),
            icon = spec.key,
            updatedAt = now,
        )
        val nextDeleted = deletedProjects.toMutableMap().apply {
            remove(folder.id)
            remove(tombstoneNameKey(clean))
        }
        return copy(
            sectionCollapsed = false,
            projects = projects + folder,
            updatedAt = now,
            deletedProjects = nextDeleted,
        ) to folder
    }

    fun updateProject(
        projectId: String,
        name: String? = null,
        color: String? = null,
        collapsed: Boolean? = null,
        iconId: Int? = null,
        icon: String? = null,
    ): ProjectStoreState {
        val now = System.currentTimeMillis()
        val metaChanged = name != null || color != null || iconId != null || icon != null
        val nextDeleted = deletedProjects.toMutableMap()
        val nextProjects = projects.map { p ->
            if (p.id != projectId) p
            else {
                val nextSpec = if (icon != null || iconId != null) {
                    ProjectIconCatalog.specFor(icon ?: p.icon, iconId ?: p.iconId)
                } else null
                val nextName = name?.trim()?.take(60)?.takeIf { it.isNotEmpty() } ?: p.name
                if (metaChanged) {
                    nextDeleted.remove(p.id)
                    nextDeleted.remove(tombstoneNameKey(nextName))
                }
                p.copy(
                    name = nextName,
                    color = if (color != null) ProjectPalette.pick(color) else p.color,
                    collapsed = collapsed ?: p.collapsed,
                    iconId = nextSpec?.fallbackGtanId?.coerceIn(1, 19) ?: p.iconId,
                    icon = nextSpec?.key ?: p.icon,
                    updatedAt = if (metaChanged) now else p.updatedAt,
                )
            }
        }
        return copy(
            projects = nextProjects,
            updatedAt = if (metaChanged) now else updatedAt,
            deletedProjects = nextDeleted,
        )
    }

    fun deleteProject(projectId: String, nowMs: Long = System.currentTimeMillis()): ProjectStoreState {
        val target = projects.firstOrNull { it.id == projectId } ?: return this
        val nextDeleted = deletedProjects.toMutableMap()
        nextDeleted[target.id] = maxOf(nextDeleted[target.id] ?: 0L, nowMs)
        val nameKey = tombstoneNameKey(target.name)
        nextDeleted[nameKey] = maxOf(nextDeleted[nameKey] ?: 0L, nowMs)
        return copy(
            projects = projects.filterNot { it.id == projectId },
            updatedAt = maxOf(updatedAt, nowMs),
            deletedProjects = nextDeleted,
        )
    }

    fun updateChatTitle(convId: String, newTitle: String, nowMs: Long = System.currentTimeMillis()): ProjectStoreState {
        val normId = normalizeConvId(convId)
        val clean = newTitle.trim().take(120)
        if (normId.isEmpty() || clean.isEmpty()) return this
        var changed = false
        val nextProjects = projects.map { p ->
            var pChanged = false
            val nextItems = p.items.map { item ->
                if (item.convId == normId && item.title != clean) {
                    pChanged = true
                    changed = true
                    item.copy(title = clean)
                } else {
                    item
                }
            }
            if (pChanged) p.copy(items = nextItems, updatedAt = maxOf(p.updatedAt, nowMs)) else p
        }
        return if (changed) copy(projects = nextProjects, updatedAt = maxOf(updatedAt, nowMs)) else this
    }

    fun assignChat(projectId: String, convId: String?, title: String, nowMs: Long = System.currentTimeMillis()): ProjectStoreState {
        val cleanTitle = title.trim().take(120)
        val normId = normalizeConvId(convId).ifEmpty {
            if (cleanTitle.isEmpty()) return this
            "title:${cleanTitle.lowercase(Locale.US).hashCode().toUInt().toString(16)}"
        }
        val finalTitle = cleanTitle.ifEmpty { "Chat ${normId.take(6)}" }
        val href = if (normId.startsWith("title:")) "/app" else "/app/$normId"
        val effectiveAddedAt = maxOf(nowMs, (removedChats[normId] ?: 0L) + 1L)
        val newItem = ProjectChatItem(convId = normId, href = href, title = finalTitle, addedAt = effectiveAddedAt)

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
        val nextRemoved = if (removedChats.containsKey(normId)) {
            removedChats.toMutableMap().apply { remove(normId) }
        } else {
            removedChats
        }
        return copy(sectionCollapsed = false, projects = updated, updatedAt = nowMs, removedChats = nextRemoved)
    }

    fun removeChat(convId: String? = null, title: String? = null, nowMs: Long = System.currentTimeMillis()): ProjectStoreState {
        val normId = normalizeConvId(convId)
        val normTitle = title?.trim()?.lowercase(Locale.US).orEmpty()
        val nextRemoved = removedChats.toMutableMap()
        if (normId.isNotEmpty()) {
            nextRemoved[normId] = maxOf(nextRemoved[normId] ?: 0L, nowMs)
        }
        val updatedProjects = projects.map { p ->
            val kept = ArrayList<ProjectChatItem>(p.items.size)
            for (item in p.items) {
                val matched = (normId.isNotEmpty() && item.convId == normId) ||
                    (normTitle.isNotEmpty() && item.title.trim().lowercase(Locale.US) == normTitle)
                if (matched) {
                    if (item.convId.isNotEmpty()) {
                        nextRemoved[item.convId] = maxOf(nextRemoved[item.convId] ?: 0L, nowMs)
                    }
                } else {
                    kept.add(item)
                }
            }
            p.copy(items = kept)
        }
        return copy(
            projects = updatedProjects,
            updatedAt = maxOf(updatedAt, nowMs),
            removedChats = nextRemoved,
        )
    }

    fun mergeFrom(incoming: ProjectStoreState): ProjectStoreState {
        val mergedDeleted = LinkedHashMap<String, Long>(deletedProjects)
        for ((k, ts) in incoming.deletedProjects) {
            if (k.isNotBlank() && ts > 0L) {
                mergedDeleted[k] = maxOf(mergedDeleted[k] ?: 0L, ts)
            }
        }
        val mergedRemoved = LinkedHashMap<String, Long>(removedChats)
        for ((k, ts) in incoming.removedChats) {
            if (k.isNotBlank() && ts > 0L) {
                mergedRemoved[k] = maxOf(mergedRemoved[k] ?: 0L, ts)
            }
        }

        fun isDeleted(p: ProjectFolder): Boolean {
            val delById = mergedDeleted[p.id] ?: 0L
            val delByName = mergedDeleted[tombstoneNameKey(p.name)] ?: 0L
            val delAt = maxOf(delById, delByName)
            return delAt > 0L && delAt >= p.updatedAt
        }

        fun isChatRemoved(it: ProjectChatItem): Boolean {
            val remAt = mergedRemoved[it.convId] ?: 0L
            return remAt > 0L && remAt >= it.addedAt
        }

        val mutable = projects
            .filterNot { isDeleted(it) }
            .map { p -> p.copy(items = p.items.filterNot { isChatRemoved(it) }) }
            .toMutableList()
        for (inc in incoming.projects) {
            if (isDeleted(inc)) continue
            val idx = mutable.indexOfFirst {
                it.id == inc.id || it.name.equals(inc.name, ignoreCase = true)
            }
            if (idx >= 0) {
                val cur = mutable[idx]
                val existingIds = cur.items.map { it.convId }.toMutableSet()
                val mergedItems = cur.items.toMutableList()
                for (it in inc.items) {
                    if (isChatRemoved(it)) continue
                    if (existingIds.add(it.convId)) mergedItems.add(it)
                }
                val preferIncomingMeta = inc.updatedAt > cur.updatedAt
                mutable[idx] = cur.copy(
                    name = if (preferIncomingMeta) inc.name else cur.name,
                    color = if (preferIncomingMeta) inc.color else cur.color,
                    items = mergedItems,
                    icon = if (preferIncomingMeta && inc.icon.isNotBlank()) inc.icon else cur.icon.ifBlank { inc.icon },
                    iconId = if (preferIncomingMeta) inc.iconId else if (cur.iconId != 1) cur.iconId else inc.iconId,
                    updatedAt = maxOf(cur.updatedAt, inc.updatedAt),
                )
            } else {
                mutable.add(inc.copy(items = inc.items.filterNot { isChatRemoved(it) }))
            }
        }
        // Enforce global uniqueness of convId across all folders: if a chat was moved on one
        // device and still exists in its old folder on another, keep the placement with the newest addedAt.
        val winnerFolderIdxByConv = HashMap<String, Pair<Int, Long>>()
        for (fIdx in mutable.indices) {
            for (it in mutable[fIdx].items) {
                val prev = winnerFolderIdxByConv[it.convId]
                if (prev == null || it.addedAt > prev.second) {
                    winnerFolderIdxByConv[it.convId] = fIdx to it.addedAt
                }
            }
        }
        val deduplicated = mutable.mapIndexed { fIdx, folder ->
            val kept = folder.items.filter { it -> winnerFolderIdxByConv[it.convId]?.first == fIdx }
            if (kept.size == folder.items.size) folder else folder.copy(items = kept)
        }
        // Prune superseded tombstones for surviving chats & folders so stale devices never resurrect them
        for (folder in deduplicated) {
            mergedDeleted.remove(folder.id)
            mergedDeleted.remove(tombstoneNameKey(folder.name))
            for (it in folder.items) {
                mergedRemoved.remove(it.convId)
            }
        }
        return copy(
            projects = deduplicated,
            updatedAt = maxOf(updatedAt, incoming.updatedAt),
            deletedProjects = mergedDeleted,
            removedChats = mergedRemoved,
        )
    }

    companion object {
        private val APP_PATH_RE = Regex("""/app/([A-Za-z0-9_-]+)""")

        fun tombstoneNameKey(name: String): String = "name:${name.trim().lowercase(Locale.US)}"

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
                val storeUpdatedAt = obj.optLong("updatedAt", 0L).coerceAtLeast(0L)
                val delMap = LinkedHashMap<String, Long>()
                val delObj = obj.optJSONObject("deletedProjects")
                if (delObj != null) {
                    val keys = delObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()?.trim().orEmpty()
                        val ts = delObj.optLong(k, 0L)
                        if (k.isNotEmpty() && ts > 0L) delMap[k] = ts
                    }
                }
                val remMap = LinkedHashMap<String, Long>()
                val remObj = obj.optJSONObject("removedChats")
                if (remObj != null) {
                    val keys = remObj.keys()
                    while (keys.hasNext()) {
                        val rawKey = keys.next() ?: continue
                        val k = normalizeConvId(rawKey)
                        val ts = remObj.optLong(rawKey, 0L)
                        if (k.isNotEmpty() && ts > 0L) {
                            remMap[k] = maxOf(remMap[k] ?: 0L, ts)
                        }
                    }
                }
                val arr = obj.optJSONArray("projects")
                    ?: return ProjectStoreState(
                        sectionCollapsed = secCollapsed,
                        updatedAt = storeUpdatedAt,
                        deletedProjects = delMap,
                        removedChats = remMap,
                    )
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
                    val projUpdatedAt = po.optLong("updatedAt", 0L).coerceAtLeast(0L)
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
                    folders.add(ProjectFolder(id, name, color, collapsed, items, iconId, icon, projUpdatedAt))
                }
                ProjectStoreState(
                    version = 1,
                    sectionCollapsed = secCollapsed,
                    projects = folders,
                    updatedAt = storeUpdatedAt,
                    deletedProjects = delMap,
                    removedChats = remMap,
                )
            } catch (_: Throwable) {
                ProjectStoreState()
            }
        }
    }
}
