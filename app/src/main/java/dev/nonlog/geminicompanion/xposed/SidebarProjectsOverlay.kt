package dev.nonlog.geminicompanion.xposed

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import dev.nonlog.geminicompanion.model.CompanionSettings
import dev.nonlog.geminicompanion.model.ProjectFolder
import dev.nonlog.geminicompanion.model.ProjectIconCatalog
import dev.nonlog.geminicompanion.model.ProjectPalette
import dev.nonlog.geminicompanion.model.ProjectStoreState
import dev.nonlog.geminicompanion.storage.CompanionBridge
import dev.nonlog.geminicompanion.storage.WebDavSyncClient
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure native Compose Sidebar Projects controller & authentic Google Gemini Bottom Sheet flows:
 * - Zero fake View overlays on the sidebar (100% rendered inside Gemini's own Jetpack Compose
 *   SideNav `LazyColumn` via [NativeRobinHooks] using `ckup`, `ckuo`, `ckuv`, `ckuw`, and `clbu`
 *   with 36 authentic Google Lumi 24dp outlined drawables).
 * - Action sheets replicate Google's own `ThreadsActionsBottomSheetStyle` (flat borderless
 *   56dp rows with 24dp leading Lumi vector icons, zero boxed colored cards).
 */
class SidebarProjectsOverlay(
    private val activity: Activity,
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
    private val onSettingsChanged: (CompanionSettings) -> Unit = {},
) {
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

    private fun lumiIcon(vararg names: String) = ProjectIconCatalog.resolveNamedHostDrawable(activity, *names)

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
            title = "Move to project",
            subtitle = cleanTitle,
            edgeToEdgeList = true,
        ) { sheet, body, p ->
            if (state.projects.isEmpty()) {
                body.addView(TextView(activity).apply {
                    text = "No projects yet. Create one below to add this chat."
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setTextColor(p.textSecondary)
                    setPadding(dp(20f), dp(8f), dp(20f), dp(14f))
                })
            } else {
                for (proj in state.projects) {
                    val isCurrent = currentAssigned?.id == proj.id
                    val iconId = ProjectIconCatalog.resolveHostDrawableId(activity, proj.icon, proj.iconId)
                    val iconDrawable = if (iconId != 0) runCatching { activity.getDrawable(iconId)?.mutate() }.getOrNull() else null
                    body.addView(
                        GeminiSheetHelper.makeSheetListRow(
                            activity,
                            proj.name,
                            p,
                            icon = iconDrawable,
                            trailing = if (isCurrent) "✓" else "${proj.items.size}",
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
                        icon = lumiIcon("assistant_lumi_icons_undo_24", "assistant_lumi_icons_close_24"),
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

            body.addView(
                GeminiSheetHelper.makeSheetListRow(
                    activity,
                    "New project & move here",
                    p,
                    icon = lumiIcon("assistant_lumi_icons_add_24"),
                ) {
                    sheet.dismiss()
                    showCreateOrRenameSheet(
                        existing = null,
                        pendingAssignChat = normId to cleanTitle,
                    )
                }
            )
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
        GeminiSheetHelper.showBottomSheet(
            activity,
            title = "Projects options",
            edgeToEdgeList = true,
        ) { sheet, body, p ->
            body.addView(GeminiSheetHelper.makeSheetListRow(
                activity,
                "WebDAV Sync",
                p,
                icon = lumiIcon("gs_cloud_rond100_vd_theme_24", "assistant_lumi_icons_public_24"),
                trailing = if (settings.hasValidWebDav) "Configured" else "Set up",
                highlighted = settings.hasValidWebDav,
            ) {
                sheet.dismiss()
                showWebDavSheet()
            })
            if (settings.hasValidWebDav) {
                body.addView(GeminiSheetHelper.makeSheetListRow(
                    activity,
                    "Sync WebDAV now",
                    p,
                    icon = lumiIcon("assistant_lumi_icons_autorenew_24"),
                ) {
                    sheet.dismiss()
                    triggerWebDavSync(settings, showToast = true)
                })
            }
            body.addView(GeminiSheetHelper.makeSheetListRow(
                activity,
                "Replace Notebooks section",
                p,
                icon = lumiIcon("assistant_lumi_icons_side_nav_24", "assistant_lumi_icons_tune_24"),
                trailing = if (settings.replaceNotebooks) "ON" else "OFF",
            ) {
                val next = settings.copy(replaceNotebooks = !settings.replaceNotebooks)
                CompanionBridge.saveSettings(activity, next)
                onSettingsChanged(next)
                sheet.dismiss()
            })
            body.addView(GeminiSheetHelper.makeSheetListRow(
                activity,
                "Copy Projects JSON",
                p,
                icon = lumiIcon("assistant_lumi_icons_copy_24"),
            ) {
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Gemini Projects", CompanionBridge.loadProjects(activity).toJsonString(2)))
                Toast.makeText(activity, "Copied Projects JSON", Toast.LENGTH_SHORT).show()
                sheet.dismiss()
            })
            body.addView(GeminiSheetHelper.makeSheetListRow(
                activity,
                "Import Projects JSON from clipboard",
                p,
                icon = lumiIcon("assistant_lumi_icons_upload_file_24"),
            ) {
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
            title = "WebDAV Sync",
            subtitle = "Shares gemini-projects.json with desktop Gemini Companion",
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

    /**
     * Exact native Gemini Android action sheet (matches long-pressing a conversation in `All`):
     * flat 56dp borderless rows with 24dp leading Google Lumi vector icons — zero boxed blue cards.
     */
    private fun showFolderOptionsSheet(proj: ProjectFolder) {
        GeminiSheetHelper.showBottomSheet(
            activity,
            title = proj.name,
            subtitle = "${proj.items.size} conversations",
            edgeToEdgeList = true,
        ) { sheet, body, p ->
            body.addView(GeminiSheetHelper.makeSheetListRow(
                activity,
                "New chat in project",
                p,
                icon = lumiIcon("assistant_lumi_icons_gemini_chat_24", "assistant_lumi_icons_edit_square_24"),
            ) {
                sheet.dismiss()
                startNewChatInProject(proj)
            })
            body.addView(GeminiSheetHelper.makeSheetListRow(
                activity,
                "Manage chats",
                p,
                icon = lumiIcon("assistant_lumi_icons_checklist_24", "assistant_lumi_icons_folder_open_24"),
            ) {
                sheet.dismiss()
                showAddChatsSheet(proj)
            })
            body.addView(GeminiSheetHelper.makeSheetListRow(
                activity,
                "Edit name & icon",
                p,
                icon = lumiIcon("assistant_lumi_icons_edit_24"),
            ) {
                sheet.dismiss()
                showCreateOrRenameSheet(proj)
            })
            body.addView(GeminiSheetHelper.makeSheetListRow(
                activity,
                "Projects & WebDAV sync",
                p,
                icon = lumiIcon("assistant_lumi_icons_tune_24"),
            ) {
                sheet.dismiss()
                showProjectsMenuSheet()
            })
            body.addView(GeminiSheetHelper.makeSheetListRow(
                activity,
                "Delete project",
                p,
                icon = lumiIcon("assistant_lumi_icons_delete_24"),
                danger = true,
            ) {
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

        GeminiSheetHelper.showBottomSheet(
            activity,
            title = "Manage chats · ${proj.name}",
            edgeToEdgeList = true,
        ) { sheet, body, p ->
            for ((cid, title) in entries) {
                val key = title.lowercase(Locale.US)
                val normCid = ProjectStoreState.normalizeConvId(cid)
                var isChecked = selectedKeys.contains(key) || (normCid.isNotEmpty() && selectedIds.contains(normCid))
                val row = GeminiSheetHelper.makeSheetListRow(
                    activity,
                    title,
                    p,
                    icon = lumiIcon("assistant_lumi_icons_chat_bubble_24"),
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
            val btnWrap = FrameLayout(activity).apply {
                setPadding(dp(20f), dp(10f), dp(20f), dp(4f))
            }
            val saveBtn = GeminiSheetHelper.makePillButton(activity, "Save", p, primary = true) {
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
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }
            btnWrap.addView(saveBtn)
            body.addView(btnWrap)
        }
    }

    /**
     * Visual 6-column Google Lumi vector icon grid (36 authentic icons rendered directly from
     * Google App's own vector drawables, synced 1:1 with Desktop via `icon` key).
     */
    fun showCreateOrRenameSheet(
        existing: ProjectFolder?,
        pendingAssignChat: Pair<String, String>? = null,
    ) {
        val currentState = CompanionBridge.loadProjects(activity)
        val selectedColor = existing?.color ?: ProjectPalette.pick(null, currentState.projects.size)
        var selectedIconKey = ProjectIconCatalog.normalizeKey(existing?.icon, existing?.iconId ?: 1)

        GeminiSheetHelper.showBottomSheet(
            activity,
            title = if (existing == null) "New project" else "Edit project",
            subtitle = if (pendingAssignChat != null) "Will move '${pendingAssignChat.second}' into this project" else null,
        ) { sheet, body, p ->
            val input = GeminiSheetHelper.makeOutlinedInput(
                activity,
                "Project name",
                existing?.name.orEmpty(),
                p,
            )
            body.addView(input)

            val selectedLabelTv = TextView(activity).apply {
                val spec = ProjectIconCatalog.specFor(selectedIconKey)
                text = "Icon · ${spec.label}"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(p.textSecondary)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(2f); bottomMargin = dp(10f) }
            }
            body.addView(selectedLabelTv)

            val gridContainer = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(14f) }
            }

            data class CellHolder(val key: String, val label: String, val cell: FrameLayout, val iv: ImageView)
            val cells = ArrayList<CellHolder>(ProjectIconCatalog.ALL.size)

            fun refreshGridSelection() {
                for (h in cells) {
                    val active = h.key == selectedIconKey
                    if (active) selectedLabelTv.text = "Icon · ${h.label}"
                    h.iv.drawable?.setTint(if (active) p.onPrimaryContainer else p.textPrimary)
                    h.cell.background = GradientDrawable().apply {
                        setColor(if (active) p.primaryContainer else Color.TRANSPARENT)
                        cornerRadius = dp(14f).toFloat()
                        if (active) {
                            setStroke(dp(1.5f), p.primary)
                        } else {
                            setStroke(dp(1f), p.outlineSubtle)
                        }
                    }
                }
            }

            val cols = 6
            val specs = ProjectIconCatalog.ALL
            var idx = 0
            while (idx < specs.size) {
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(8f) }
                }
                for (c in 0 until cols) {
                    if (idx < specs.size) {
                        val spec = specs[idx]
                        val resId = ProjectIconCatalog.resolveHostDrawableId(activity, spec.key, spec.fallbackGtanId)
                        val drawable = if (resId != 0) runCatching { activity.getDrawable(resId)?.mutate() }.getOrNull() else null
                        val iv = ImageView(activity).apply {
                            if (drawable != null) setImageDrawable(drawable)
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            layoutParams = FrameLayout.LayoutParams(dp(22f), dp(22f), Gravity.CENTER)
                        }
                        val cell = FrameLayout(activity).apply {
                            minimumHeight = dp(44f)
                            contentDescription = spec.label
                            isClickable = true
                            isFocusable = true
                            layoutParams = LinearLayout.LayoutParams(0, dp(44f), 1f).apply {
                                if (c < cols - 1) marginEnd = dp(8f)
                            }
                            addView(iv)
                            setOnClickListener {
                                selectedIconKey = spec.key
                                refreshGridSelection()
                            }
                        }
                        cells.add(CellHolder(spec.key, spec.label, cell, iv))
                        row.addView(cell)
                    } else {
                        row.addView(FrameLayout(activity).apply {
                            layoutParams = LinearLayout.LayoutParams(0, dp(44f), 1f).apply {
                                if (c < cols - 1) marginEnd = dp(8f)
                            }
                        })
                    }
                    idx++
                }
                gridContainer.addView(row)
            }
            refreshGridSelection()
            body.addView(gridContainer)

            val btnRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            if (existing == null && pendingAssignChat == null) {
                btnRow.addView(GeminiSheetHelper.makePillButton(activity, "Options", p, tonal = true) {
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
                val spec = ProjectIconCatalog.specFor(selectedIconKey)
                val cur = CompanionBridge.loadProjects(activity)
                val next = if (existing == null) {
                    val (st, created) = cur.createProject(name, selectedColor, spec.fallbackGtanId, spec.key)
                    if (created != null && pendingAssignChat != null) {
                        st.assignChat(created.id, pendingAssignChat.first.ifEmpty { null }, pendingAssignChat.second)
                    } else {
                        st
                    }
                } else {
                    cur.updateProject(existing.id, name = name, color = selectedColor, iconId = spec.fallbackGtanId, icon = spec.key)
                }
                CompanionBridge.saveProjects(activity, next)
                notifyProjectsMutated(triggerSync = true)
                sheet.dismiss()
            }.apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
            body.addView(btnRow)
        }
    }
}
