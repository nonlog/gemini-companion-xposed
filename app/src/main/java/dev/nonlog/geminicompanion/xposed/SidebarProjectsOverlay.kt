package dev.nonlog.geminicompanion.xposed

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import dev.nonlog.geminicompanion.model.CompanionSettings
import dev.nonlog.geminicompanion.model.ProjectFolder
import dev.nonlog.geminicompanion.model.ProjectPalette
import dev.nonlog.geminicompanion.model.ProjectStoreState
import dev.nonlog.geminicompanion.storage.CompanionBridge

class SidebarProjectsOverlay(
    private val activity: Activity,
) {
    private var pillButton: TextView? = null
    private var panelContainer: LinearLayout? = null
    private var panelScrollContent: LinearLayout? = null
    private var isPanelOpen = false
    private var cachedDrawerContainer: ViewGroup? = null
    private var latestSidebarTitles: List<String> = emptyList()
    private var latestCurrentChatTitle: String = ""
    private var latestCurrentConvId: String = ""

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
            pillButton?.visibility = View.GONE
            if (!drawerVisible) closePanel()
            return
        }

        val titles = UiNodeInspector.extractSidebarChatTitles(drawerNodes)
        if (titles.isNotEmpty()) {
            latestSidebarTitles = titles
        }

        val pill = ensurePillButton(drawerContainer)
        val state = CompanionBridge.loadProjects(activity)
        val count = state.projects.size
        val nextLabel = if (count > 0) "Projects ($count)" else "Projects"
        if (pill.text?.toString() != nextLabel) {
            pill.text = nextLabel
        }
        if (pill.visibility != View.VISIBLE) {
            pill.visibility = View.VISIBLE
            pill.bringToFront()
        }

        if (isPanelOpen && panelContainer?.visibility != View.VISIBLE) {
            panelContainer?.visibility = View.VISIBLE
            panelContainer?.bringToFront()
        }
    }

    fun hide() {
        pillButton?.visibility = View.GONE
        closePanel()
    }

    private fun dp(v: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v, activity.resources.displayMetrics
    ).toInt()

    private fun isDarkTheme(): Boolean {
        val mask = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return mask == Configuration.UI_MODE_NIGHT_YES
    }

    private fun ensurePillButton(drawerContainer: ViewGroup): TextView {
        pillButton?.let { existing ->
            if (existing.parent !== drawerContainer) {
                (existing.parent as? ViewGroup)?.removeView(existing)
                drawerContainer.addView(existing)
            }
            return existing
        }

        val dark = isDarkTheme()
        val bgColor = if (dark) Color.parseColor("#2A2D32") else Color.parseColor("#E8F0FE")
        val textColor = if (dark) Color.parseColor("#A8C7FA") else Color.parseColor("#0B57D0")

        val btn = TextView(activity).apply {
            text = "Projects"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(textColor)
            gravity = Gravity.CENTER
            setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dp(99f).toFloat()
            }
            elevation = dp(4f).toFloat()
            isClickable = true
            isFocusable = true
            setOnClickListener { togglePanel(drawerContainer) }
        }

        // Top header bar gap between "Gemini" logo (left) and "Search chats" (right)
        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL,
        ).apply {
            topMargin = dp(56f)
            marginStart = dp(10f)
        }
        btn.layoutParams = lp
        drawerContainer.addView(btn)
        pillButton = btn
        return btn
    }

    private fun togglePanel(drawerContainer: ViewGroup) {
        if (isPanelOpen) {
            closePanel()
        } else {
            openPanel(drawerContainer)
        }
    }

    private fun closePanel() {
        isPanelOpen = false
        panelContainer?.visibility = View.GONE
    }

    private fun openPanel(drawerContainer: ViewGroup) {
        isPanelOpen = true
        val panel = ensurePanelView(drawerContainer)
        renderPanelContent()
        panel.visibility = View.VISIBLE
        panel.bringToFront()
    }

    private fun ensurePanelView(drawerContainer: ViewGroup): LinearLayout {
        panelContainer?.let { existing ->
            if (existing.parent !== drawerContainer) {
                (existing.parent as? ViewGroup)?.removeView(existing)
                drawerContainer.addView(existing)
            }
            return existing
        }

        val dark = isDarkTheme()
        val surface = if (dark) Color.parseColor("#F51B1C1E") else Color.parseColor("#F8FFFFFF")
        val border = if (dark) Color.parseColor("#33FFFFFF") else Color.parseColor("#22000000")
        val textPrimary = if (dark) Color.parseColor("#E3E3E3") else Color.parseColor("#1F1F1F")
        val accent = if (dark) Color.parseColor("#A8C7FA") else Color.parseColor("#0B57D0")

        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
            background = GradientDrawable().apply {
                setColor(surface)
                cornerRadius = dp(18f).toFloat()
                setStroke(dp(1f), border)
            }
            elevation = dp(12f).toFloat()
            isClickable = true
        }

        // Header toolbar inside Projects panel
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10f) }
        }

        val titleTv = TextView(activity).apply {
            text = "Projects"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        fun makeActionChip(label: String, onClick: () -> Unit): TextView = TextView(activity).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(accent)
            setPadding(dp(9f), dp(5f), dp(9f), dp(5f))
            setOnClickListener { onClick() }
        }

        header.addView(titleTv)
        header.addView(makeActionChip("+ New") { showCreateOrRenameDialog(null) })
        header.addView(makeActionChip("Backup") { showBackupDialog() })
        header.addView(makeActionChip("Done") { closePanel() })

        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        val listContent = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(listContent)

        panel.addView(header)
        panel.addView(scroll)

        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ).apply {
            topMargin = dp(102f)
            bottomMargin = dp(82f)
            marginStart = dp(12f)
            marginEnd = dp(12f)
        }
        panel.layoutParams = lp
        drawerContainer.addView(panel)

        panelContainer = panel
        panelScrollContent = listContent
        return panel
    }

    private fun renderPanelContent() {
        val list = panelScrollContent ?: return
        list.removeAllViews()

        val state = CompanionBridge.loadProjects(activity)
        val dark = isDarkTheme()
        val textPrimary = if (dark) Color.parseColor("#E3E3E3") else Color.parseColor("#1F1F1F")
        val textSecondary = if (dark) Color.parseColor("#9AA0A6") else Color.parseColor("#5F6368")
        val cardBg = if (dark) Color.parseColor("#26282C") else Color.parseColor("#F1F3F4")
        val accent = if (dark) Color.parseColor("#A8C7FA") else Color.parseColor("#0B57D0")

        if (state.projects.isEmpty()) {
            val empty = TextView(activity).apply {
                text = "No projects yet.\nTap '+ New' to create a folder and group related Gemini conversations."
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTextColor(textSecondary)
                setPadding(dp(8f), dp(18f), dp(8f), dp(18f))
            }
            list.addView(empty)
            return
        }

        for (proj in state.projects) {
            val folderCard = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
                background = GradientDrawable().apply {
                    setColor(cardBg)
                    cornerRadius = dp(14f).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(10f) }
            }

            // Folder header row
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                setOnClickListener {
                    val updated = CompanionBridge.loadProjects(activity)
                        .updateProject(proj.id, collapsed = !proj.collapsed)
                    CompanionBridge.saveProjects(activity, updated)
                    renderPanelContent()
                }
            }

            val dot = View(activity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(10f), dp(10f)).apply { marginEnd = dp(10f) }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor(proj.color))
                }
            }

            val nameTv = TextView(activity).apply {
                val chevron = if (proj.collapsed) "▸" else "▾"
                text = "$chevron  ${proj.name}  (${proj.items.size})"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(textPrimary)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            val addChatsBtn = TextView(activity).apply {
                text = "+ Chats"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(accent)
                setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
                setOnClickListener { showAddChatsToProjectDialog(proj) }
            }

            val moreBtn = TextView(activity).apply {
                text = "⋯"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTextColor(textSecondary)
                setPadding(dp(8f), dp(2f), dp(4f), dp(2f))
                setOnClickListener { showFolderOptionsDialog(proj) }
            }

            row.addView(dot)
            row.addView(nameTv)
            row.addView(addChatsBtn)
            row.addView(moreBtn)
            folderCard.addView(row)

            if (!proj.collapsed) {
                if (proj.items.isEmpty()) {
                    val hint = TextView(activity).apply {
                        text = "Tap '+ Chats' to add conversations from your sidebar."
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        setTextColor(textSecondary)
                        setPadding(dp(20f), dp(8f), dp(4f), dp(2f))
                    }
                    folderCard.addView(hint)
                } else {
                    for (item in proj.items) {
                        val chatRow = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(18f), dp(8f), dp(2f), dp(6f))
                            isClickable = true
                            setOnClickListener { openProjectChat(item.convId, item.title) }
                        }
                        val titleTv = TextView(activity).apply {
                            text = item.title
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                            setTextColor(textPrimary)
                            maxLines = 1
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        }
                        val rmBtn = TextView(activity).apply {
                            text = "×"
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                            setTextColor(textSecondary)
                            setPadding(dp(10f), dp(2f), dp(6f), dp(2f))
                            setOnClickListener {
                                val next = CompanionBridge.loadProjects(activity).removeChat(item.convId, item.title)
                                CompanionBridge.saveProjects(activity, next)
                                renderPanelContent()
                            }
                        }
                        chatRow.addView(titleTv)
                        chatRow.addView(rmBtn)
                        folderCard.addView(chatRow)
                    }
                }
            }

            list.addView(folderCard)
        }
    }

    private fun openProjectChat(convId: String, title: String) {
        closePanel()
        // 1. Prefer native in-drawer click by title for instant zero-reload SPA navigation
        if (UiNodeInspector.clickSidebarChatByTitle(cachedDrawerContainer, title)) {
            return
        }
        // 2. Fallback to official Gemini Deep Link if we have a real convId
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

    private fun showAddChatsToProjectDialog(proj: ProjectFolder) {
        val candidates = LinkedHashSet<String>()
        if (latestCurrentChatTitle.isNotBlank()) candidates.add(latestCurrentChatTitle)
        candidates.addAll(latestSidebarTitles)

        if (candidates.isEmpty()) {
            Toast.makeText(activity, "No sidebar conversations visible yet", Toast.LENGTH_SHORT).show()
            return
        }

        val items = candidates.toTypedArray()
        val checked = BooleanArray(items.size) { idx ->
            proj.items.any { it.title.equals(items[idx], ignoreCase = true) }
        }

        AlertDialog.Builder(activity)
            .setTitle("Add chats to ${proj.name}")
            .setMultiChoiceItems(items, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("Save") { _, _ ->
                var state = CompanionBridge.loadProjects(activity)
                for (i in items.indices) {
                    val title = items[i]
                    val cid = if (title == latestCurrentChatTitle && latestCurrentConvId.isNotBlank()) latestCurrentConvId else null
                    if (checked[i]) {
                        state = state.assignChat(proj.id, cid, title)
                    } else if (proj.items.any { it.title.equals(title, ignoreCase = true) }) {
                        state = state.removeChat(cid, title)
                    }
                }
                CompanionBridge.saveProjects(activity, state)
                renderPanelContent()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showFolderOptionsDialog(proj: ProjectFolder) {
        val options = arrayOf("Add chats from sidebar", "Rename / Change color", "Delete project")
        AlertDialog.Builder(activity)
            .setTitle(proj.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showAddChatsToProjectDialog(proj)
                    1 -> showCreateOrRenameDialog(proj)
                    2 -> {
                        val next = CompanionBridge.loadProjects(activity).deleteProject(proj.id)
                        CompanionBridge.saveProjects(activity, next)
                        renderPanelContent()
                    }
                }
            }
            .show()
    }

    private fun showCreateOrRenameDialog(existing: ProjectFolder?) {
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(14f), dp(20f), dp(8f))
        }
        val input = EditText(activity).apply {
            hint = "Project name (e.g. Conduit, VPS)"
            setText(existing?.name.orEmpty())
            setSingleLine(true)
        }
        layout.addView(input)

        var selectedColor = existing?.color ?: ProjectPalette.pick(null, CompanionBridge.loadProjects(activity).projects.size)
        val colorRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12f) }
        }
        val swatches = mutableListOf<View>()
        for (hex in ProjectPalette.COLORS) {
            val sw = View(activity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(24f), dp(24f)).apply { marginEnd = dp(8f) }
                isClickable = true
                setOnClickListener {
                    selectedColor = hex
                    swatches.forEach { s ->
                        val c = s.tag as String
                        s.background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(Color.parseColor(c))
                            if (c == selectedColor) setStroke(dp(2.5f), Color.WHITE)
                        }
                    }
                }
                tag = hex
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor(hex))
                    if (hex == selectedColor) setStroke(dp(2.5f), Color.WHITE)
                }
            }
            swatches.add(sw)
            colorRow.addView(sw)
        }
        layout.addView(colorRow)

        AlertDialog.Builder(activity)
            .setTitle(if (existing == null) "New project" else "Edit project")
            .setView(layout)
            .setPositiveButton(if (existing == null) "Create" else "Save") { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) return@setPositiveButton
                val cur = CompanionBridge.loadProjects(activity)
                val next = if (existing == null) {
                    cur.createProject(name, selectedColor).first
                } else {
                    cur.updateProject(existing.id, name = name, color = selectedColor)
                }
                CompanionBridge.saveProjects(activity, next)
                renderPanelContent()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showBackupDialog() {
        val options = arrayOf("Copy Projects JSON to clipboard", "Import Projects JSON from clipboard")
        AlertDialog.Builder(activity)
            .setTitle("Sync Projects (Web Compatible)")
            .setItems(options) { _, which ->
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                when (which) {
                    0 -> {
                        val json = CompanionBridge.loadProjects(activity).toJsonString(2)
                        cm.setPrimaryClip(ClipData.newPlainText("Gemini Projects", json))
                        Toast.makeText(activity, "Copied Projects JSON", Toast.LENGTH_SHORT).show()
                    }
                    1 -> {
                        val raw = cm.primaryClip?.getItemAt(0)?.coerceToText(activity)?.toString().orEmpty()
                        if (raw.isBlank()) {
                            Toast.makeText(activity, "Clipboard is empty", Toast.LENGTH_SHORT).show()
                            return@setItems
                        }
                        val incoming = ProjectStoreState.fromJsonString(raw)
                        if (incoming.projects.isEmpty()) {
                            Toast.makeText(activity, "No valid projects found in clipboard", Toast.LENGTH_SHORT).show()
                            return@setItems
                        }
                        val merged = CompanionBridge.loadProjects(activity).mergeFrom(incoming)
                        CompanionBridge.saveProjects(activity, merged)
                        renderPanelContent()
                        Toast.makeText(activity, "Imported ${incoming.projects.size} projects", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }
}
