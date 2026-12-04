package dev.nonlog.geminicompanion.xposed

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import dev.nonlog.geminicompanion.model.CompanionSettings
import dev.nonlog.geminicompanion.model.ProjectFolder
import dev.nonlog.geminicompanion.model.ProjectPalette
import dev.nonlog.geminicompanion.model.ProjectStoreState
import dev.nonlog.geminicompanion.storage.CompanionBridge
import dev.nonlog.geminicompanion.storage.WebDavSyncClient
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure native Compose Sidebar Projects controller & Material 3 Bottom Sheet flows:
 * - Zero fake View overlays on the sidebar (100% rendered inside Gemini's own Jetpack Compose
 *   SideNav `LazyColumn` via [NativeRobinHooks] using `ckup`, `ckuo`, `ckuv`, and `ckuw`).
 * - Authentic Google Material 3 Blue edge-to-edge bottom sheets for creating/editing folders,
 *   moving chats, and bi-directional WebDAV sync.
 */
class SidebarProjectsOverlay(
    private val activity: Activity,
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
    private val onSettingsChanged: (CompanionSettings) -> Unit = {},
) {
    private data class IconOption(val iconId: Int, val label: String)

    companion object {
        private val ICON_OPTIONS = listOf(
            IconOption(1, "Folder"),
            IconOption(12, "Code"),
            IconOption(14, "Research"),
            IconOption(6, "Finance"),
            IconOption(19, "Star"),
        )
    }

    private val syncExecutor = Executors.newSingleThreadExecutor()
    private val syncInFlight = AtomicBoolean(false)

    private var cachedDrawerContainer: ViewGroup? = null
    private var latestSidebarTitles: List<String> = emptyList()
    private var latestCurrentChatTitle: String = ""
    private var latestCurrentConvId: String = ""
    private var lastAutoSyncAt: Long = 0L
    private var pendingNewChatProjectId: String? = null
    private var pendingNewChatFromConvId: String = ""
    private var pendingNewChatAt: Long = 0L

    fun updateCurrentChatContext(convId: String?, title: String?) {
        if (!convId.isNullOrBlank()) latestCurrentConvId = ProjectStoreState.normalizeConvId(convId)
        if (!title.isNullOrBlank()) latestCurrentChatTitle = title.trim()
    }

    fun attachOrUpdate(
        drawerContainer: ViewGroup,
        drawerNodes: List<UiNodeSnapshot>,
        settings: CompanionSettings,
        drawerVisible: Boolean,
    ) {
        cachedDrawerContainer = drawerContainer
        if (!settings.enabled || !settings.projectsEnabled || !drawerVisible) {
            return
        }

        val titles = UiNodeInspector.extractSidebarChatTitles(drawerNodes)
        if (titles.isNotEmpty()) {
            latestSidebarTitles = titles
        }
        if (NativeRobinHooks.activeConvId.isNotBlank()) {
            latestCurrentConvId = NativeRobinHooks.activeConvId
        }
        if (NativeRobinHooks.activeChatTitle.isNotBlank()) {
            latestCurrentChatTitle = NativeRobinHooks.activeChatTitle
        }

        val targetProjId = pendingNewChatProjectId
        if (targetProjId != null) {
            if (System.currentTimeMillis() - pendingNewChatAt > 10 * 60_000L) {
                pendingNewChatProjectId = null
            } else if (latestCurrentConvId.isNotBlank() && latestCurrentConvId != pendingNewChatFromConvId) {
                pendingNewChatProjectId = null
                val updated = CompanionBridge.loadProjects(activity)
                    .assignChat(targetProjId, latestCurrentConvId, latestCurrentChatTitle.ifBlank { "New chat" })
                CompanionBridge.saveProjects(activity, updated)
                notifyProjectsMutated(triggerSync = true)
            }
        }

        maybeAutoSyncWebDav(settings)
    }

    fun hide() {
        // Native Compose items live inside Gemini's own LazyColumn; nothing to hide.
    }

    @Suppress("UNUSED_PARAMETER")
    fun syncScrollFrame(drawerContainer: ViewGroup, settings: CompanionSettings) {
        // No-op: native Compose LazyColumn handles scrolling natively at 120fps.
    }

    fun toggleProjectCollapsed(projectId: String) {
        val cur = CompanionBridge.loadProjects(activity)
        val target = cur.projects.firstOrNull { it.id == projectId } ?: return
        val updated = cur.updateProject(projectId, collapsed = !target.collapsed)
        CompanionBridge.saveProjects(activity, updated)
        notifyProjectsMutated(triggerSync = false)
    }

    fun showFolderOptionsById(projectId: String) {
        val proj = CompanionBridge.loadProjects(activity).projects.firstOrNull { it.id == projectId } ?: return
        showFolderOptionsSheet(proj)
    }

    fun openUnindexedChat(title: String) {
        openProjectChat("", title)
    }

    fun showMoveChatToProjectSheet(rawThreadId: String, rawTitle: String) {
        val normId = ProjectStoreState.normalizeConvId(rawThreadId)
        val cleanTitle = rawTitle.trim().ifEmpty { "Selected conversation" }
        val state = CompanionBridge.loadProjects(activity)
        val currentAssigned = state.findProjectForChat(normId, cleanTitle)

        GeminiSheetHelper.showBottomSheet(
            activity,
            "Move to project",
            cleanTitle,
        ) { sheet, body, p ->
            if (state.projects.isEmpty()) {
                body.addView(TextView(activity).apply {
                    text = "No projects yet. Create a folder below to add this chat."
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    setTextColor(p.textSecondary)
                    setPadding(0, dp(2f), 0, dp(12f))
                })
            } else {
                for (proj in state.projects) {
                    val isCurrent = currentAssigned?.id == proj.id
                    body.addView(
                        GeminiSheetHelper.makeSheetListRow(
                            activity,
                            proj.name,
                            p,
                            trailing = if (isCurrent) "Current · ✓" else "${proj.items.size}",
                            highlighted = isCurrent,
                        ) {
                            val next = CompanionBridge.loadProjects(activity)
                                .assignChat(proj.id, normId.ifEmpty { null }, cleanTitle)
                            CompanionBridge.saveProjects(activity, next)
                            notifyProjectsMutated(triggerSync = true)
                            Toast.makeText(activity, "Moved to ${proj.name}", Toast.LENGTH_SHORT).show()
                            sheet.dismiss()
                        }
                    )
                }
            }

            if (currentAssigned != null) {
                body.addView(
                    GeminiSheetHelper.makeSheetListRow(
                        activity,
                        "Remove from ${currentAssigned.name}",
                        p,
                        danger = true,
                    ) {
                        val next = CompanionBridge.loadProjects(activity)
                            .removeChat(normId.ifEmpty { null }, cleanTitle)
                        CompanionBridge.saveProjects(activity, next)
                        notifyProjectsMutated(triggerSync = true)
                        sheet.dismiss()
                    }
                )
            }

            val newBtn = GeminiSheetHelper.makePillButton(
                activity,
                "+ New project & move here",
                p,
                tonal = true,
            ) {
                sheet.dismiss()
                showCreateOrRenameSheet(
                    existing = null,
                    pendingAssignChat = normId to cleanTitle,
                )
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(6f) }
            }
            body.addView(newBtn)
        }
    }

    private fun notifyProjectsMutated(triggerSync: Boolean) {
        val settings = CompanionBridge.loadSettings(activity)
        NativeRobinHooks.notifyStateChanged(activity)
        if (triggerSync && settings.hasValidWebDav && settings.webdavAutoSync) {
            triggerWebDavSync(settings, showToast = false)
        }
    }

    private fun dp(v: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v, activity.resources.displayMetrics
    ).toInt()

    fun showProjectsMenuSheet() {
        val settings = CompanionBridge.loadSettings(activity)
        GeminiSheetHelper.showBottomSheet(activity, "Projects", "Sync & display options") { sheet, body, p ->
            body.addView(GeminiSheetHelper.makeSheetListRow(
                activity,
                "WebDAV Sync",
                p,
                trailing = if (settings.hasValidWebDav) "Configured" else "Set up",
                highlighted = settings.hasValidWebDav,
            ) {
                sheet.dismiss()
                showWebDavSheet()
            })
            if (settings.hasValidWebDav) {
                body.addView(GeminiSheetHelper.makeSheetListRow(activity, "Sync WebDAV now", p) {
                    sheet.dismiss()
                    triggerWebDavSync(settings, showToast = true)
                })
            }
            body.addView(GeminiSheetHelper.makeSheetListRow(
                activity,
                "Replace Notebooks section",
                p,
                trailing = if (settings.replaceNotebooks) "ON" else "OFF",
                highlighted = settings.replaceNotebooks,
            ) {
                val next = settings.copy(replaceNotebooks = !settings.replaceNotebooks)
                CompanionBridge.saveSettings(activity, next)
                onSettingsChanged(next)
                sheet.dismiss()
            })
            body.addView(GeminiSheetHelper.makeSheetListRow(activity, "Copy Projects JSON", p) {
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Gemini Projects", CompanionBridge.loadProjects(activity).toJsonString(2)))
                Toast.makeText(activity, "Copied Projects JSON", Toast.LENGTH_SHORT).show()
                sheet.dismiss()
            })
            body.addView(GeminiSheetHelper.makeSheetListRow(activity, "Import Projects JSON from clipboard", p) {
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val raw = cm.primaryClip?.getItemAt(0)?.coerceToText(activity)?.toString().orEmpty()
                val incoming = ProjectStoreState.fromJsonString(raw)
                if (incoming.projects.isEmpty()) {
                    Toast.makeText(activity, "No valid projects in clipboard", Toast.LENGTH_SHORT).show()
                } else {
                    val merged = CompanionBridge.loadProjects(activity).mergeFrom(incoming)
                    CompanionBridge.saveProjects(activity, merged)
                    notifyProjectsMutated(triggerSync = false)
                    Toast.makeText(activity, "Imported ${incoming.projects.size} projects", Toast.LENGTH_SHORT).show()
                }
                sheet.dismiss()
            })
        }
    }

    private fun showWebDavSheet() {
        val settings = CompanionBridge.loadSettings(activity)
        GeminiSheetHelper.showBottomSheet(
            activity,
            "WebDAV Sync",
            "Shares gemini-projects.json with desktop Gemini Companion",
        ) { sheet, body, p ->
            val urlIn = GeminiSheetHelper.makeOutlinedInput(activity, "Server URL (https://dav.example.com/dav)", settings.webdavUrl, p, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
            val userIn = GeminiSheetHelper.makeOutlinedInput(activity, "Username", settings.webdavUsername, p)
            val passIn = GeminiSheetHelper.makeOutlinedInput(activity, "Password / App password", settings.webdavPassword, p, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
            val pathIn = GeminiSheetHelper.makeOutlinedInput(activity, "Remote file path (gemini-projects.json)", settings.webdavPath, p)
            body.addView(urlIn)
            body.addView(userIn)
            body.addView(passIn)
            body.addView(pathIn)

            val btnRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(6f)
                }
            }
            btnRow.addView(GeminiSheetHelper.makePillButton(activity, "Cancel", p) {
                sheet.dismiss()
            }.apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8f) } })
            btnRow.addView(GeminiSheetHelper.makePillButton(activity, "Save & Sync", p, primary = true) {
                val url = urlIn.text?.toString()?.trim().orEmpty()
                val next = settings.copy(
                    webdavEnabled = url.isNotEmpty(),
                    webdavUrl = url,
                    webdavUsername = userIn.text?.toString()?.trim().orEmpty(),
                    webdavPassword = passIn.text?.toString().orEmpty(),
                    webdavPath = pathIn.text?.toString()?.trim().orEmpty().ifEmpty { "gemini-projects.json" },
                )
                CompanionBridge.saveSettings(activity, next)
                onSettingsChanged(next)
                sheet.dismiss()
                if (next.hasValidWebDav) {
                    triggerWebDavSync(next, showToast = true)
                } else {
                    Toast.makeText(activity, "WebDAV disabled", Toast.LENGTH_SHORT).show()
                }
            }.apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
            body.addView(btnRow)
        }
    }

    private fun maybeAutoSyncWebDav(settings: CompanionSettings) {
        if (!settings.hasValidWebDav || !settings.webdavAutoSync) return
        val now = System.currentTimeMillis()
        if (now - lastAutoSyncAt < 60_000L) return
        lastAutoSyncAt = now
        triggerWebDavSync(settings, showToast = false)
    }

    private fun triggerWebDavSync(settings: CompanionSettings, showToast: Boolean) {
        if (!syncInFlight.compareAndSet(false, true)) return
        syncExecutor.execute {
            try {
                val local = CompanionBridge.loadProjects(activity)
                val res = WebDavSyncClient.sync(settings, local)
                if (res.ok && res.mergedState != null) {
                    CompanionBridge.saveProjects(activity, res.mergedState)
                    val updatedSettings = settings.copy(webdavLastSyncAt = System.currentTimeMillis())
                    CompanionBridge.saveSettings(activity, updatedSettings)
                    mainHandler.post {
                        NativeRobinHooks.notifyStateChanged(activity)
                        if (showToast) Toast.makeText(activity, res.message, Toast.LENGTH_SHORT).show()
                    }
                } else if (showToast) {
                    mainHandler.post {
                        Toast.makeText(activity, "WebDAV: ${res.message}", Toast.LENGTH_LONG).show()
                    }
                }
            } finally {
                syncInFlight.set(false)
            }
        }
    }

    private fun openProjectChat(convId: String, title: String) {
        if (UiNodeInspector.clickSidebarChatByTitle(cachedDrawerContainer, title)) return
        val cleanId = ProjectStoreState.normalizeConvId(convId)
        if (cleanId.isNotEmpty() && !cleanId.startsWith("title:")) {
            runCatching {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://gemini.google.com/app/$cleanId")).apply {
                    setPackage("com.google.android.googlequicksearchbox")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                activity.startActivity(intent)
            }.onFailure {
                Toast.makeText(activity, "Scroll sidebar to load '$title'", Toast.LENGTH_SHORT).show()
            }
        } else {
            Toast.makeText(activity, "Scroll sidebar to load '$title'", Toast.LENGTH_SHORT).show()
        }
    }

    private fun startNewChatInProject(proj: ProjectFolder) {
        pendingNewChatProjectId = proj.id
        pendingNewChatFromConvId = NativeRobinHooks.activeConvId
        pendingNewChatAt = System.currentTimeMillis()
        val clicked = UiNodeInspector.clickSidebarChatByTitle(cachedDrawerContainer, "New chat") ||
            UiNodeInspector.clickSidebarChatByTitle(cachedDrawerContainer, "新对话")
        if (clicked) {
            Toast.makeText(activity, "New chat will be saved to ${proj.name}", Toast.LENGTH_SHORT).show()
        } else {
            runCatching {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://gemini.google.com/app")).apply {
                    setPackage("com.google.android.googlequicksearchbox")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                activity.startActivity(intent)
                Toast.makeText(activity, "New chat will be saved to ${proj.name}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showFolderOptionsSheet(proj: ProjectFolder) {
        GeminiSheetHelper.showBottomSheet(activity, proj.name, "${proj.items.size} conversations") { sheet, body, p ->
            body.addView(GeminiSheetHelper.makeSheetListRow(activity, "New chat in ${proj.name}", p, highlighted = true) {
                sheet.dismiss()
                startNewChatInProject(proj)
            })
            body.addView(GeminiSheetHelper.makeSheetListRow(activity, "Add or remove chats", p) {
                sheet.dismiss()
                showAddChatsSheet(proj)
            })
            body.addView(GeminiSheetHelper.makeSheetListRow(activity, "Rename / Change icon", p) {
                sheet.dismiss()
                showCreateOrRenameSheet(proj)
            })
            body.addView(GeminiSheetHelper.makeSheetListRow(activity, "Sync & Projects options", p) {
                sheet.dismiss()
                showProjectsMenuSheet()
            })
            body.addView(GeminiSheetHelper.makeSheetListRow(activity, "Delete project", p, danger = true) {
                val next = CompanionBridge.loadProjects(activity).deleteProject(proj.id)
                CompanionBridge.saveProjects(activity, next)
                notifyProjectsMutated(triggerSync = true)
                sheet.dismiss()
            })
        }
    }

    private fun showAddChatsSheet(proj: ProjectFolder) {
        val candidateMap = LinkedHashMap<String, Pair<String?, String>>()
        for (kt in NativeRobinHooks.getRecentThreadsList()) {
            if (kt.title.isNotBlank()) {
                candidateMap.putIfAbsent(kt.title.lowercase(Locale.US), kt.normConvId.ifBlank { null } to kt.title)
            }
        }
        if (latestCurrentChatTitle.isNotBlank()) {
            candidateMap.putIfAbsent(
                latestCurrentChatTitle.lowercase(Locale.US),
                latestCurrentConvId.ifBlank { null } to latestCurrentChatTitle,
            )
        }
        for (t in latestSidebarTitles) {
            if (t.isNotBlank()) {
                candidateMap.putIfAbsent(t.lowercase(Locale.US), null to t)
            }
        }
        for (existingItem in proj.items) {
            candidateMap.putIfAbsent(
                existingItem.title.lowercase(Locale.US),
                existingItem.convId.ifBlank { null } to existingItem.title,
            )
        }

        if (candidateMap.isEmpty()) {
            Toast.makeText(activity, "No sidebar conversations loaded yet", Toast.LENGTH_SHORT).show()
            return
        }

        val entries = candidateMap.values.toList()
        val selectedKeys = HashSet<String>(proj.items.map { it.title.lowercase(Locale.US) })
        val selectedIds = HashSet<String>(proj.items.map { ProjectStoreState.normalizeConvId(it.convId) }.filter { it.isNotEmpty() })

        GeminiSheetHelper.showBottomSheet(activity, "Manage chats · ${proj.name}") { sheet, body, p ->
            for ((cid, title) in entries) {
                val key = title.lowercase(Locale.US)
                val normCid = ProjectStoreState.normalizeConvId(cid)
                var isChecked = selectedKeys.contains(key) || (normCid.isNotEmpty() && selectedIds.contains(normCid))
                val row = GeminiSheetHelper.makeSheetListRow(
                    activity,
                    title,
                    p,
                    trailing = if (isChecked) "✓" else "",
                    highlighted = isChecked,
                ) {}
                val trailingTv = row.getChildAt(row.childCount - 1) as? TextView
                row.setOnClickListener {
                    isChecked = !isChecked
                    if (isChecked) {
                        selectedKeys.add(key)
                        if (normCid.isNotEmpty()) selectedIds.add(normCid)
                    } else {
                        selectedKeys.remove(key)
                        if (normCid.isNotEmpty()) selectedIds.remove(normCid)
                    }
                    trailingTv?.text = if (isChecked) "✓" else ""
                }
                body.addView(row)
            }
            val saveBtn = GeminiSheetHelper.makePillButton(activity, "Save changes", p, primary = true) {
                var state = CompanionBridge.loadProjects(activity)
                for ((cid, title) in entries) {
                    val key = title.lowercase(Locale.US)
                    val normCid = ProjectStoreState.normalizeConvId(cid)
                    val wantSelected = selectedKeys.contains(key) || (normCid.isNotEmpty() && selectedIds.contains(normCid))
                    val wasInProj = proj.items.any {
                        it.title.equals(title, ignoreCase = true) ||
                            (normCid.isNotEmpty() && ProjectStoreState.normalizeConvId(it.convId) == normCid)
                    }
                    if (wantSelected) {
                        state = state.assignChat(proj.id, cid, title)
                    } else if (wasInProj) {
                        state = state.removeChat(cid, title)
                    }
                }
                CompanionBridge.saveProjects(activity, state)
                notifyProjectsMutated(triggerSync = true)
                sheet.dismiss()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(8f)
                }
            }
            body.addView(saveBtn)
        }
    }

    fun showCreateOrRenameSheet(
        existing: ProjectFolder?,
        pendingAssignChat: Pair<String, String>? = null,
    ) {
        val currentState = CompanionBridge.loadProjects(activity)
        val selectedColor = existing?.color ?: ProjectPalette.pick(null, currentState.projects.size)
        var selectedIconId = existing?.iconId ?: 1

        GeminiSheetHelper.showBottomSheet(
            activity,
            if (existing == null) "New project" else "Edit project",
            if (pendingAssignChat != null) "Will move '${pendingAssignChat.second}' into this project" else null,
        ) { sheet, body, p ->
            val input = GeminiSheetHelper.makeOutlinedInput(
                activity,
                "Project name (e.g. Conduit, VPS)",
                existing?.name.orEmpty(),
                p,
            )
            body.addView(input)

            val iconLabel = TextView(activity).apply {
                text = "Sidebar icon"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(p.textSecondary)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(4f); bottomMargin = dp(8f) }
            }
            body.addView(iconLabel)

            val hScroll = HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(16f) }
            }
            val chipRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val iconChips = ArrayList<Pair<Int, TextView>>()
            fun refreshIconChips() {
                for ((id, tv) in iconChips) {
                    val active = id == selectedIconId
                    tv.setTextColor(if (active) p.onPrimaryContainer else p.textSecondary)
                    tv.background = GradientDrawable().apply {
                        setColor(if (active) p.primaryContainer else p.surfaceContainer)
                        cornerRadius = dp(99f).toFloat()
                        if (!active) setStroke(dp(1f), p.outlineSubtle)
                    }
                }
            }
            for (opt in ICON_OPTIONS) {
                val chip = TextView(activity).apply {
                    text = opt.label
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    typeface = android.graphics.Typeface.create("google-sans-medium", android.graphics.Typeface.NORMAL)
                    setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
                    isClickable = true
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = dp(8f) }
                    setOnClickListener {
                        selectedIconId = opt.iconId
                        refreshIconChips()
                    }
                }
                iconChips.add(opt.iconId to chip)
                chipRow.addView(chip)
            }
            refreshIconChips()
            hScroll.addView(chipRow)
            body.addView(hScroll)

            val btnRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            if (existing == null && pendingAssignChat == null) {
                btnRow.addView(GeminiSheetHelper.makePillButton(activity, "Sync & Options", p, tonal = true) {
                    sheet.dismiss()
                    showProjectsMenuSheet()
                }.apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8f) } })
            } else {
                btnRow.addView(GeminiSheetHelper.makePillButton(activity, "Cancel", p) {
                    sheet.dismiss()
                }.apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8f) } })
            }

            btnRow.addView(GeminiSheetHelper.makePillButton(activity, if (existing == null) "Create" else "Save", p, primary = true) {
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) return@makePillButton
                val cur = CompanionBridge.loadProjects(activity)
                val next = if (existing == null) {
                    val (st, created) = cur.createProject(name, selectedColor, selectedIconId)
                    if (created != null && pendingAssignChat != null) {
                        st.assignChat(created.id, pendingAssignChat.first.ifEmpty { null }, pendingAssignChat.second)
                    } else {
                        st
                    }
                } else {
                    cur.updateProject(existing.id, name = name, color = selectedColor, iconId = selectedIconId)
                }
                CompanionBridge.saveProjects(activity, next)
                notifyProjectsMutated(triggerSync = true)
                sheet.dismiss()
            }.apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
            body.addView(btnRow)
        }
    }
}
