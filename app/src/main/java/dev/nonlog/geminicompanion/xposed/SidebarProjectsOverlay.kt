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
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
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
 * Pure native Compose Sidebar Projects controller & pixel-exact Google Gemini Bottom Sheet flows:
 * - Sidebar items are rendered natively inside Gemini's Jetpack Compose SideNav `LazyColumn`
 *   via [NativeRobinHooks] (`ckup`, `ckuo`, `ckuv`, `ckuw`, `clbu`) with 42 authentic Lumi
 *   `wght300rond100` 24dp vector drawables.
 * - Action sheets match Gemini's native `bmgw.e` long-press menu 1:1: headerless drag handle,
 *   `#1C1C1C` surface, `48dp` top corners, `56dp` flat borderless rows, `24dp` Lumi icons,
 *   `17.5sp` `#F2F2F2` text, and neutral `#F2F2F2` Delete row.
 */
class SidebarProjectsOverlay(
    private val activity: Activity,
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
    private val onSettingsChanged: (CompanionSettings) -> Unit = {},
) {
    private val syncExecutor = Executors.newSingleThreadExecutor()
    private val syncInFlight = AtomicBoolean(false)
    private val syncQueued = AtomicBoolean(false)

    private var cachedDrawerContainer: ViewGroup? = null
    private var latestSidebarTitles: List<String> = emptyList()
    private var latestCurrentChatTitle: String = ""
    private var latestCurrentConvId: String = ""
    private var lastAutoSyncAt: Long = 0L

    private fun lumiIcon(vararg names: String) = ProjectIconCatalog.resolveNamedHostDrawable(activity, *names)

    fun updateCurrentChatContext(convId: String?, title: String?) {
        if (!convId.isNullOrBlank()) latestCurrentConvId = ProjectStoreState.normalizeConvId(convId)
        if (!title.isNullOrBlank()) latestCurrentChatTitle = title.trim()
    }

    fun onActiveThreadChanged(convId: String, title: String) {
        updateCurrentChatContext(convId, title)
    }

    fun onPendingNewChatAssigned(projectName: String) {
        notifyProjectsMutated(triggerSync = true)
        Toast.makeText(activity, "Saved to $projectName", Toast.LENGTH_SHORT).show()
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

    fun removeChatFromProject(rawThreadId: String, rawTitle: String) {
        val normId = ProjectStoreState.normalizeConvId(rawThreadId)
        val cleanTitle = rawTitle.trim()
        val cur = CompanionBridge.loadProjects(activity)
        val assigned = cur.findProjectForChat(normId, cleanTitle) ?: return
        val next = cur.removeChat(normId.ifEmpty { null }, cleanTitle)
        CompanionBridge.saveProjects(activity, next)
        notifyProjectsMutated(triggerSync = true)
        Toast.makeText(activity, "Removed from ${assigned.name}", Toast.LENGTH_SHORT).show()
    }

    fun showMoveChatToProjectSheet(rawThreadId: String, rawTitle: String) {
        val normId = ProjectStoreState.normalizeConvId(rawThreadId)
        val cleanTitle = rawTitle.trim().ifEmpty { "Selected conversation" }
        val state = CompanionBridge.loadProjects(activity)
        val currentAssigned = state.findProjectForChat(normId, cleanTitle)

        GeminiSheetHelper.showBottomSheet(
            activity,
            title = null,
            subtitle = null,
            edgeToEdgeList = true,
        ) { sheet, body, p ->
            if (state.projects.isEmpty()) {
                body.addView(TextView(activity).apply {
                    text = "No projects yet. Tap below to create one."
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    setTextColor(p.textSecondary)
                    setPadding(dp(24f), dp(4f), dp(24f), dp(14f))
                })
            } else {
                for (proj in state.projects) {
                    val isCurrent = currentAssigned?.id == proj.id
                    val iconDrawable = ProjectIconCatalog.createDrawable(activity, proj.icon, proj.iconId, sizeDp = 24f)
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
                            Toast.makeText(activity, "Added to ${proj.name}", Toast.LENGTH_SHORT).show()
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
                        icon = lumiIcon("assistant_lumi_icons_undo_24", "gs2_undo_wght300rond100_vd_theme_24"),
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
                    icon = lumiIcon("assistant_lumi_icons_add_24", "gs2_add_wght300rond100_vd_theme_24"),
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
            title = null,
            subtitle = null,
            edgeToEdgeList = true,
        ) { sheet, body, p ->
            if (settings.hasValidWebDav) {
                body.addView(GeminiSheetHelper.makeSheetListRow(
                    activity,
                    "Sync WebDAV now",
                    p,
                    icon = lumiIcon("assistant_lumi_icons_autorenew_24", "gs2_autorenew_wght300rond100_vd_theme_24"),
                ) {
                    sheet.dismiss()
                    triggerWebDavSync(settings, showToast = true)
                })
            }
            body.addView(GeminiSheetHelper.makeSheetListRow(
                activity,
                "WebDAV sync",
                p,
                icon = lumiIcon("gs_cloud_rond100_vd_theme_24", "assistant_lumi_icons_public_24"),
                trailing = if (settings.hasValidWebDav) "Configured" else "Set up",
            ) {
                sheet.dismiss()
                showWebDavSheet()
            })
            body.addView(GeminiSheetHelper.makeSheetListRow(
                activity,
                "AI Auto-Rename",
                p,
                icon = ProjectIconCatalog.createDrawable(activity, "sparkle", sizeDp = 24f),
                trailing = if (settings.hasValidAutoRename) settings.normalizedAutoRenameModel else "Off",
            ) {
                sheet.dismiss()
                showAutoRenameSheet()
            })
            body.addView(GeminiSheetHelper.makeSheetListRow(
                activity,
                "Replace Notebooks",
                p,
                icon = lumiIcon("assistant_lumi_icons_side_nav_24", "gs2_side_nav_wght300rond100_vd_theme_24"),
                trailing = if (settings.replaceNotebooks) "ON" else "OFF",
            ) {
                val next = settings.copy(replaceNotebooks = !settings.replaceNotebooks)
                CompanionBridge.saveSettings(activity, next)
                onSettingsChanged(next)
                sheet.dismiss()
            })
            body.addView(GeminiSheetHelper.makeSheetListRow(
                activity,
                "Compact top menu + Connectors",
                p,
                icon = lumiIcon("assistant_lumi_icons_tune_24", "gs2_tune_wght300rond100_vd_theme_24"),
                trailing = if (settings.compactTopNav) "ON" else "OFF",
            ) {
                val next = settings.copy(compactTopNav = !settings.compactTopNav)
                CompanionBridge.saveSettings(activity, next)
                onSettingsChanged(next)
                sheet.dismiss()
            })
            body.addView(GeminiSheetHelper.makeSheetListRow(
                activity,
                "Copy Projects JSON",
                p,
                icon = lumiIcon("assistant_lumi_icons_copy_24", "gs2_copy_wght300rond100_vd_theme_24"),
            ) {
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Gemini Projects", CompanionBridge.loadProjects(activity).toJsonString(2)))
                Toast.makeText(activity, "Copied Projects JSON", Toast.LENGTH_SHORT).show()
                sheet.dismiss()
            })
            body.addView(GeminiSheetHelper.makeSheetListRow(
                activity,
                "Import Projects JSON",
                p,
                icon = lumiIcon("assistant_lumi_icons_upload_file_24", "gs_upload_file_wght300rond100_vd_theme_24"),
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

    fun showAutoRenameSheet() {
        val settings = CompanionBridge.loadSettings(activity)
        GeminiSheetHelper.showBottomSheet(
            activity,
            title = "AI Auto-Rename",
            subtitle = "Fixes chats where Gemini copies your first prompt as the title",
        ) { sheet, body, p ->
            var enabledState = settings.autoRenameEnabled
            val toggleRow = GeminiSheetHelper.makeSheetListRow(
                activity,
                "Enable AI Auto-Rename",
                p,
                trailing = if (enabledState) "ON" else "OFF",
            ) {
                enabledState = !enabledState
            }
            toggleRow.setOnClickListener {
                enabledState = !enabledState
                val tv = (toggleRow as? ViewGroup)?.let { vg ->
                    (0 until vg.childCount).map { vg.getChildAt(it) }.filterIsInstance<TextView>().lastOrNull()
                }
                tv?.text = if (enabledState) "ON" else "OFF"
            }
            body.addView(toggleRow)

            val urlIn = GeminiSheetHelper.makeOutlinedInput(
                activity,
                "API URL (blank = Gemini API, or OpenAI /v1 URL)",
                settings.autoRenameApiUrl,
                p,
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            )
            val keyIn = GeminiSheetHelper.makeOutlinedInput(
                activity,
                "API Key",
                settings.autoRenameApiKey,
                p,
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            )
            val modelIn = GeminiSheetHelper.makeOutlinedInput(
                activity,
                "Model ID (${CompanionSettings.DEFAULT_AUTO_RENAME_MODEL})",
                settings.normalizedAutoRenameModel,
                p,
            )
            val statusTv = TextView(activity).apply {
                textSize = 12.5f
                setTextColor(p.textSecondary)
                setPadding(dp(4f), dp(4f), dp(4f), dp(6f))
                text = "Default model: ${CompanionSettings.DEFAULT_AUTO_RENAME_MODEL}"
            }
            body.addView(urlIn)
            body.addView(keyIn)
            body.addView(modelIn)
            body.addView(statusTv)

            val buildNext = {
                settings.copy(
                    autoRenameEnabled = enabledState,
                    autoRenameApiUrl = urlIn.text?.toString()?.trim().orEmpty(),
                    autoRenameApiKey = keyIn.text?.toString()?.trim().orEmpty(),
                    autoRenameModel = modelIn.text?.toString()?.trim().orEmpty()
                        .ifEmpty { CompanionSettings.DEFAULT_AUTO_RENAME_MODEL },
                )
            }

            val btnRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(6f)
                }
            }
            btnRow.addView(GeminiSheetHelper.makePillButton(activity, "Test", p) {
                val next = buildNext()
                if (next.autoRenameApiKey.isEmpty()) {
                    statusTv.text = "Please enter an API Key first"
                    return@makePillButton
                }
                statusTv.text = "Testing ${next.normalizedAutoRenameModel}…"
                syncExecutor.execute {
                    val res = dev.nonlog.geminicompanion.storage.AiAutoRenameClient.generateTitle(
                        next,
                        "帮我排查 OnePlus 12 上 Tailscale 无线 ADB 连接超时的问题",
                    )
                    mainHandler.post {
                        statusTv.text = if (res.ok) "OK → ${res.title}" else "Error: ${res.error}"
                    }
                }
            }.apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8f) } })

            btnRow.addView(GeminiSheetHelper.makePillButton(activity, "Save", p, primary = true) {
                val next = buildNext()
                CompanionBridge.saveSettings(activity, next)
                onSettingsChanged(next)
                sheet.dismiss()
                Toast.makeText(
                    activity,
                    if (next.hasValidAutoRename) "AI Auto-Rename saved (${next.normalizedAutoRenameModel})" else "AI Auto-Rename saved",
                    Toast.LENGTH_SHORT,
                ).show()
            }.apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
            body.addView(btnRow)
        }
    }

    fun triggerAiRenameForThread(
        normId: String,
        rawId: String,
        currentTitle: String,
        firstPrompt: String,
        force: Boolean = false,
    ) {
        val settings = CompanionBridge.loadSettings(activity)
        if (!force && !settings.hasValidAutoRename) return
        if (settings.autoRenameApiKey.trim().isEmpty()) {
            if (force) Toast.makeText(activity, "Configure AI Auto-Rename API Key first", Toast.LENGTH_SHORT).show()
            return
        }
        val effectiveNorm = normId.ifEmpty { ProjectStoreState.normalizeConvId(rawId) }
        if (!force && NativeRobinHooks.isAutoRenameAttempted(effectiveNorm)) return
        val promptSource = firstPrompt.trim().ifEmpty {
            NativeRobinHooks.getCapturedPromptForConv(effectiveNorm).ifEmpty { currentTitle.trim() }
        }
        if (promptSource.length < 4) return

        NativeRobinHooks.markAutoRenameAttempted(effectiveNorm)
        if (force) {
            Toast.makeText(activity, "Generating title…", Toast.LENGTH_SHORT).show()
        }
        syncExecutor.execute {
            val res = dev.nonlog.geminicompanion.storage.AiAutoRenameClient.generateTitle(settings, promptSource)
            android.util.Log.i("GeminiCompanion", "AI Auto-Rename ($effectiveNorm): ok=${res.ok} title='${res.title}' err='${res.error}'")
            if (!res.ok || res.title.isEmpty()) {
                if (force) {
                    mainHandler.post {
                        Toast.makeText(activity, "AI Rename failed: ${res.error}", Toast.LENGTH_LONG).show()
                    }
                }
                return@execute
            }
            mainHandler.post {
                val renamed = NativeRobinHooks.renameThreadNatively(rawId.ifEmpty { effectiveNorm }, res.title, currentTitle)
                if (renamed) {
                    val curStore = CompanionBridge.loadProjects(activity)
                    val updated = curStore.updateChatTitle(effectiveNorm, res.title)
                    if (updated != curStore) {
                        CompanionBridge.saveProjects(activity, updated)
                        notifyProjectsMutated(triggerSync = true)
                    }
                    if (force) {
                        Toast.makeText(activity, "Renamed → ${res.title}", Toast.LENGTH_SHORT).show()
                    }
                } else if (force) {
                    Toast.makeText(activity, "Generated title: ${res.title} (native rename unavailable)", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun maybeAutoSyncWebDav(settings: CompanionSettings) {
        if (!settings.hasValidWebDav || !settings.webdavAutoSync) return
        val now = System.currentTimeMillis()
        if (now - lastAutoSyncAt < 60_000L) return
        lastAutoSyncAt = now
        triggerWebDavSync(settings, showToast = false)
    }

    fun triggerSyncIfConfigured() {
        val settings = CompanionBridge.loadSettings(activity)
        if (settings.hasValidWebDav && settings.webdavAutoSync) {
            triggerWebDavSync(settings, showToast = false)
        }
    }

    private fun triggerWebDavSync(settings: CompanionSettings, showToast: Boolean) {
        if (!syncInFlight.compareAndSet(false, true)) {
            syncQueued.set(true)
            return
        }
        val syncAccountKey = CompanionBridge.activeAccountKey
        val targetUrl = WebDavSyncClient.buildTargetUrl(settings.webdavUrl, settings.webdavPath, syncAccountKey)
        syncExecutor.execute {
            try {
                val localAtStart = CompanionBridge.loadProjects(activity, syncAccountKey)
                val res = WebDavSyncClient.sync(settings, localAtStart, syncAccountKey)
                android.util.Log.i("GeminiCompanion", "WebDAV sync ($targetUrl, acct='$syncAccountKey'): ok=${res.ok} msg=${res.message}")
                if (res.ok && res.mergedState != null) {
                    // Re-read latest local state after HTTP I/O and merge so main-thread
                    // deletions/moves made while sync was in flight are never overwritten.
                    val latestLocal = CompanionBridge.loadProjects(activity, syncAccountKey)
                    val finalState = latestLocal.mergeFrom(res.mergedState)
                    val projectsChanged =
                        finalState.projects != latestLocal.projects ||
                            finalState.deletedProjects != latestLocal.deletedProjects ||
                            finalState.removedChats != latestLocal.removedChats
                    if (projectsChanged) {
                        CompanionBridge.saveProjects(activity, finalState, syncAccountKey)
                    }
                    val latestSettings = CompanionBridge.loadSettings(activity)
                    val updatedSettings = latestSettings.copy(webdavLastSyncAt = System.currentTimeMillis())
                    CompanionBridge.saveSettings(activity, updatedSettings)
                    mainHandler.post {
                        if (projectsChanged && CompanionBridge.activeAccountKey == syncAccountKey) {
                            NativeRobinHooks.notifyStateChanged(activity)
                        }
                        if (showToast) Toast.makeText(activity, res.message, Toast.LENGTH_SHORT).show()
                    }
                } else if (showToast) {
                    mainHandler.post {
                        Toast.makeText(activity, "WebDAV: ${res.message}", Toast.LENGTH_LONG).show()
                    }
                }
            } finally {
                syncInFlight.set(false)
                if (syncQueued.compareAndSet(true, false)) {
                    val latest = CompanionBridge.loadSettings(activity)
                    if (latest.hasValidWebDav && latest.webdavAutoSync) {
                        triggerWebDavSync(latest, showToast = false)
                    }
                }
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
        NativeRobinHooks.armPendingNewChatForProject(proj.id, proj.name)
        val clicked = NativeRobinHooks.triggerNativeNewChat() ||
            UiNodeInspector.clickSidebarChatByTitle(cachedDrawerContainer, "Chat") ||
            UiNodeInspector.clickSidebarChatByTitle(cachedDrawerContainer, "New chat") ||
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
     * Pixel-exact replica of native Gemini Android's long-press conversation sheet (`image_967b80.png`):
     * headerless drag handle (`title = null, subtitle = null`), `#1C1C1C` surface, `56dp` rows,
     * `24dp` Lumi icons, `17.5sp` `#F2F2F2` labels, and neutral `#F2F2F2` Delete row.
     */
    fun showMoreNavSheet() {
        val folded = NativeRobinHooks.foldedQuickLinks.toList()
        val settings = CompanionBridge.loadSettings(activity)
        GeminiSheetHelper.showBottomSheet(
            activity,
            title = null,
            subtitle = null,
            edgeToEdgeList = true,
        ) { sheet, body, p ->
            for (item in folded) {
                val icon = when (item.enumName.uppercase(Locale.US)) {
                    "LIBRARY" -> lumiIcon("assistant_lumi_icons_photo_library_24", "assistant_lumi_icons_collections_bookmark_24", "assistant_lumi_icons_folder_24")
                    "IMAGES" -> lumiIcon("assistant_lumi_icons_image_24", "assistant_lumi_icons_palette_24")
                    "CUSTOMIZE" -> lumiIcon("assistant_lumi_icons_tune_24", "assistant_lumi_icons_extension_24")
                    "VIDEOS" -> lumiIcon("assistant_lumi_icons_movie_24", "assistant_lumi_icons_videocam_24")
                    "GEMS" -> lumiIcon("assistant_lumi_icons_diamond_24", "assistant_lumi_icons_auto_awesome_24")
                    else -> lumiIcon("assistant_lumi_icons_apps_24", "assistant_lumi_icons_spark_24")
                }
                body.addView(GeminiSheetHelper.makeSheetListRow(
                    activity,
                    item.displayLabel,
                    p,
                    icon = icon,
                ) {
                    sheet.dismiss()
                    NativeRobinHooks.triggerQuickLink(item.ckuo)
                })
            }
            body.addView(GeminiSheetHelper.makeSheetListRow(
                activity,
                if (settings.compactTopNav) "Expand top sidebar menu" else "Compact top sidebar menu",
                p,
                icon = lumiIcon("assistant_lumi_icons_tune_24", "gs2_tune_wght300rond100_vd_theme_24"),
            ) {
                val next = settings.copy(compactTopNav = !settings.compactTopNav)
                CompanionBridge.saveSettings(activity, next)
                onSettingsChanged(next)
                sheet.dismiss()
            })
        }
    }

    private fun showFolderOptionsSheet(proj: ProjectFolder) {
        GeminiSheetHelper.showBottomSheet(
            activity,
            title = null,
            subtitle = null,
            edgeToEdgeList = true,
        ) { sheet, body, p ->
            body.addView(GeminiSheetHelper.makeSheetListRow(
                activity,
                "New chat in project",
                p,
                icon = lumiIcon("assistant_lumi_icons_gemini_chat_24", "gs2_gemini_chat_wght300rond100_vd_theme_24", "assistant_lumi_icons_edit_square_24"),
            ) {
                sheet.dismiss()
                startNewChatInProject(proj)
            })
            body.addView(GeminiSheetHelper.makeSheetListRow(
                activity,
                "Manage chats",
                p,
                icon = lumiIcon("assistant_lumi_icons_checklist_24", "gs2_checklist_wght300rond100_vd_theme_24"),
            ) {
                sheet.dismiss()
                showAddChatsSheet(proj)
            })
            body.addView(GeminiSheetHelper.makeSheetListRow(
                activity,
                "Rename & change icon",
                p,
                icon = lumiIcon("assistant_lumi_icons_edit_24", "gs2_edit_wght300rond100_vd_theme_24"),
            ) {
                sheet.dismiss()
                showCreateOrRenameSheet(proj)
            })
            val settings = CompanionBridge.loadSettings(activity)
            if (settings.hasValidWebDav) {
                body.addView(GeminiSheetHelper.makeSheetListRow(
                    activity,
                    "Sync WebDAV now",
                    p,
                    icon = lumiIcon("assistant_lumi_icons_autorenew_24", "gs2_autorenew_wght300rond100_vd_theme_24"),
                ) {
                    sheet.dismiss()
                    triggerWebDavSync(settings, showToast = true)
                })
            }
            body.addView(GeminiSheetHelper.makeSheetListRow(
                activity,
                "Projects & WebDAV sync",
                p,
                icon = lumiIcon("assistant_lumi_icons_tune_24", "gs2_tune_wght300rond100_vd_theme_24"),
            ) {
                sheet.dismiss()
                showProjectsMenuSheet()
            })
            body.addView(GeminiSheetHelper.makeSheetListRow(
                activity,
                "Delete",
                p,
                icon = lumiIcon("assistant_lumi_icons_delete_24", "gs2_delete_wght300rond100_vd_theme_24"),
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
        fun keyFor(cid: String?, title: String): String {
            val norm = ProjectStoreState.normalizeConvId(cid)
            return if (norm.isNotEmpty()) "id:$norm" else "title:${title.trim().lowercase(Locale.US)}"
        }
        for (existingItem in proj.items) {
            if (existingItem.title.isNotBlank() || existingItem.convId.isNotBlank()) {
                val cid = existingItem.convId.ifBlank { null }
                candidateMap.putIfAbsent(keyFor(cid, existingItem.title), cid to existingItem.title)
            }
        }
        for (kt in NativeRobinHooks.getRecentThreadsList()) {
            if (kt.title.isNotBlank()) {
                val cid = kt.normConvId.ifBlank { null }
                candidateMap.putIfAbsent(keyFor(cid, kt.title), cid to kt.title)
            }
        }
        if (latestCurrentChatTitle.isNotBlank()) {
            val cid = latestCurrentConvId.ifBlank { null }
            candidateMap.putIfAbsent(keyFor(cid, latestCurrentChatTitle), cid to latestCurrentChatTitle)
        }
        for (t in latestSidebarTitles) {
            if (t.isNotBlank()) {
                val alreadyByTitle = candidateMap.values.any { it.second.equals(t, ignoreCase = true) }
                if (!alreadyByTitle) {
                    candidateMap.putIfAbsent(keyFor(null, t), null to t)
                }
            }
        }

        if (candidateMap.isEmpty()) {
            Toast.makeText(activity, "No sidebar conversations loaded yet", Toast.LENGTH_SHORT).show()
            return
        }

        val entries = candidateMap.entries.toList()
        val selectedEntryKeys = HashSet<String>()
        for ((entryKey, pair) in entries) {
            val (cid, title) = pair
            val normCid = ProjectStoreState.normalizeConvId(cid)
            val inProj = if (normCid.isNotEmpty()) {
                proj.items.any { ProjectStoreState.normalizeConvId(it.convId) == normCid }
            } else {
                proj.items.any { it.title.equals(title, ignoreCase = true) }
            }
            if (inProj) selectedEntryKeys.add(entryKey)
        }

        GeminiSheetHelper.showBottomSheet(
            activity,
            title = "Manage chats · ${proj.name}",
            edgeToEdgeList = true,
        ) { sheet, body, p ->
            for ((entryKey, pair) in entries) {
                val (_, title) = pair
                val initiallyChecked = selectedEntryKeys.contains(entryKey)
                val row = GeminiSheetHelper.makeCheckableSheetRow(
                    activity = activity,
                    label = title,
                    p = p,
                    icon = ProjectIconCatalog.createDrawable(activity, "chat", sizeDp = 22f),
                    checkIcon = lumiIcon("assistant_lumi_icons_check_24", "gs2_check_wght300rond100_vd_theme_24"),
                    initiallyChecked = initiallyChecked,
                ) { nowChecked ->
                    if (nowChecked) {
                        selectedEntryKeys.add(entryKey)
                    } else {
                        selectedEntryKeys.remove(entryKey)
                    }
                }
                body.addView(row)
            }
            val btnWrap = FrameLayout(activity).apply {
                setPadding(dp(24f), dp(10f), dp(24f), dp(6f))
            }
            val saveBtn = GeminiSheetHelper.makePillButton(activity, "Save", p, primary = true) {
                var state = CompanionBridge.loadProjects(activity)
                for ((entryKey, pair) in entries) {
                    val (cid, title) = pair
                    val normCid = ProjectStoreState.normalizeConvId(cid)
                    val wantSelected = selectedEntryKeys.contains(entryKey)
                    val wasInProj = if (normCid.isNotEmpty()) {
                        proj.items.any { ProjectStoreState.normalizeConvId(it.convId) == normCid }
                    } else {
                        proj.items.any { it.title.equals(title, ignoreCase = true) }
                    }
                    if (wantSelected) {
                        if (!wasInProj) {
                            state = state.assignChat(proj.id, cid, title)
                        }
                    } else if (wasInProj) {
                        state = if (normCid.isNotEmpty()) {
                            state.removeChat(convId = normCid, title = null)
                        } else {
                            state.removeChat(convId = null, title = title)
                        }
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
     * Visual 7x6 Google Lumi vector icon grid (42 authentic `wght300rond100` icons rendered
     * directly from Google App's own vector drawables, synced 1:1 with Desktop v1.8.0).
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
            var pickerExpanded = false

            val inputRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(14f) }
            }

            val iconTriggerIv = ImageView(activity).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = FrameLayout.LayoutParams(dp(22f), dp(22f), Gravity.CENTER)
            }
            val iconTriggerBtn = FrameLayout(activity).apply {
                isClickable = true
                isFocusable = true
                contentDescription = "Choose icon"
                layoutParams = LinearLayout.LayoutParams(dp(48f), dp(48f)).apply {
                    marginEnd = dp(10f)
                }
                addView(iconTriggerIv)
            }

            val input = GeminiSheetHelper.makeOutlinedInput(
                activity,
                "Project name",
                existing?.name.orEmpty(),
                p,
            ).apply {
                imeOptions = EditorInfo.IME_ACTION_DONE
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            inputRow.addView(iconTriggerBtn)
            inputRow.addView(input)
            body.addView(inputRow)

            val iconPickerContainer = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(12f) }
            }

            val selectedLabelTv = TextView(activity).apply {
                val spec = ProjectIconCatalog.specFor(selectedIconKey)
                text = "Icon · ${spec.label}"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(p.textSecondary)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(8f) }
            }
            iconPickerContainer.addView(selectedLabelTv)

            val gridContainer = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }

            data class CellHolder(val key: String, val label: String, val cell: FrameLayout, val iv: ImageView)
            val cells = ArrayList<CellHolder>(ProjectIconCatalog.ALL.size)

            fun refreshIconUi() {
                val spec = ProjectIconCatalog.specFor(selectedIconKey)
                val triggerDrawable = ProjectIconCatalog.createDrawable(activity, spec.key, spec.fallbackGtanId, sizeDp = 22f)
                triggerDrawable.setTint(if (pickerExpanded) p.onPrimaryContainer else p.textPrimary)
                iconTriggerIv.setImageDrawable(triggerDrawable)
                iconTriggerBtn.background = GradientDrawable().apply {
                    setColor(if (pickerExpanded) p.primaryContainer else p.surfaceContainer)
                    cornerRadius = dp(14f).toFloat()
                    setStroke(dp(if (pickerExpanded) 1.5f else 1f), if (pickerExpanded) p.primary else p.outlineSubtle)
                }
                for (h in cells) {
                    val active = h.key == selectedIconKey
                    if (active) selectedLabelTv.text = "Icon · ${h.label}"
                    h.iv.drawable?.setTint(if (active) p.onPrimaryContainer else p.textPrimary)
                    h.cell.background = GradientDrawable().apply {
                        setColor(if (active) p.primaryContainer else Color.TRANSPARENT)
                        cornerRadius = dp(12f).toFloat()
                        if (active) {
                            setStroke(dp(1.5f), p.primary)
                        } else {
                            setStroke(dp(1f), p.outlineSubtle)
                        }
                    }
                }
            }

            fun showKeyboardForInput() {
                runCatching {
                    input.requestFocus()
                    input.setSelection(input.text?.length ?: 0)
                    val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
                }
            }

            fun hideKeyboard() {
                runCatching {
                    val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.hideSoftInputFromWindow(input.windowToken, 0)
                }
            }

            iconTriggerBtn.setOnClickListener {
                pickerExpanded = !pickerExpanded
                iconPickerContainer.visibility = if (pickerExpanded) View.VISIBLE else View.GONE
                refreshIconUi()
                if (pickerExpanded) {
                    hideKeyboard()
                } else {
                    showKeyboardForInput()
                }
            }

            val cols = 7
            val specs = ProjectIconCatalog.ALL
            var idx = 0
            while (idx < specs.size) {
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(6f) }
                }
                for (c in 0 until cols) {
                    if (idx < specs.size) {
                        val spec = specs[idx]
                        val drawable = ProjectIconCatalog.createDrawable(activity, spec.key, spec.fallbackGtanId, sizeDp = 20f)
                        val iv = ImageView(activity).apply {
                            setImageDrawable(drawable)
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            layoutParams = FrameLayout.LayoutParams(dp(20f), dp(20f), Gravity.CENTER)
                        }
                        val cell = FrameLayout(activity).apply {
                            minimumHeight = dp(38f)
                            contentDescription = spec.label
                            isClickable = true
                            isFocusable = true
                            layoutParams = LinearLayout.LayoutParams(0, dp(38f), 1f).apply {
                                if (c < cols - 1) marginEnd = dp(5f)
                            }
                            addView(iv)
                            setOnClickListener {
                                selectedIconKey = spec.key
                                pickerExpanded = false
                                iconPickerContainer.visibility = View.GONE
                                refreshIconUi()
                                showKeyboardForInput()
                            }
                        }
                        cells.add(CellHolder(spec.key, spec.label, cell, iv))
                        row.addView(cell)
                    } else {
                        row.addView(FrameLayout(activity).apply {
                            layoutParams = LinearLayout.LayoutParams(0, dp(38f), 1f).apply {
                                if (c < cols - 1) marginEnd = dp(5f)
                            }
                        })
                    }
                    idx++
                }
                gridContainer.addView(row)
            }
            iconPickerContainer.addView(gridContainer)
            refreshIconUi()
            body.addView(iconPickerContainer)

            fun submitProject() {
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) {
                    showKeyboardForInput()
                    return
                }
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
            }

            input.setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    submitProject()
                    true
                } else {
                    false
                }
            }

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
                submitProject()
            }.apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
            body.addView(btnRow)

            input.post { showKeyboardForInput() }
            mainHandler.postDelayed({
                if (input.isAttachedToWindow && !pickerExpanded) showKeyboardForInput()
            }, 140L)
        }
    }
}
