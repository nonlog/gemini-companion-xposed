package dev.nonlog.geminicompanion.xposed

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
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
import dev.nonlog.geminicompanion.storage.WebDavSyncClient
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Native-fused Sidebar Projects overlay matching Gemini Android's Material 3 design language:
 * - Default (replaceNotebooks = true): seamlessly replaces the native "Notebooks" section in-place
 *   with an opaque surface-matched section (zero floating top pill, zero drop shadow).
 * - Optional (replaceNotebooks = false): subtle flat M3 chip opening a Material 3 Bottom Sheet.
 * - Full WebDAV bi-directional sync (compatible with Desktop Gemini Companion v1.5.0).
 */
class SidebarProjectsOverlay(
    private val activity: Activity,
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
    private val onSettingsChanged: (CompanionSettings) -> Unit = {},
) {
    private val syncExecutor = Executors.newSingleThreadExecutor()
    private val syncInFlight = AtomicBoolean(false)

    private var inlineSection: LinearLayout? = null
    private var inlineListContent: LinearLayout? = null
    private var fallbackChip: TextView? = null
    private var cachedDrawerContainer: ViewGroup? = null
    private var latestSidebarTitles: List<String> = emptyList()
    private var latestCurrentChatTitle: String = ""
    private var latestCurrentConvId: String = ""
    private var lastRenderedSig: String = ""
    private var lastAutoSyncAt: Long = 0L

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
            hide()
            return
        }

        val titles = UiNodeInspector.extractSidebarChatTitles(drawerNodes)
        if (titles.isNotEmpty()) {
            latestSidebarTitles = titles
        }

        maybeAutoSyncWebDav(settings)

        if (settings.replaceNotebooks) {
            fallbackChip?.visibility = View.GONE
            attachInlineOverNotebooks(drawerContainer, drawerNodes, settings)
        } else {
            inlineSection?.visibility = View.GONE
            attachFallbackChip(drawerContainer)
        }
    }

    fun hide() {
        inlineSection?.visibility = View.GONE
        fallbackChip?.visibility = View.GONE
    }

    private fun dp(v: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v, activity.resources.displayMetrics
    ).toInt()

    private fun isDarkTheme(): Boolean {
        val mask = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return mask == Configuration.UI_MODE_NIGHT_YES
    }

    private fun sidebarBgColor(): Int {
        // Exact neutral Gemini Android navigation drawer surface (#F2F0F0 light / #1E1F20 dark)
        return if (isDarkTheme()) Color.parseColor("#1E1F20") else Color.parseColor("#F2F0F0")
    }

    private var lastDrawerTopPx: Int = 0
    private var lastInlineHeightPx: Int = 0

    /**
     * Called on every frame via ViewTreeObserver.OnPreDrawListener while the drawer is open.
     * Uses hardware-accelerated translationY + clipBounds (zero requestLayout) so Projects
     * scrolls locked 1:1 at 120fps with zero lag and zero Notebooks peeking through.
     */
    fun syncScrollFrame(drawerContainer: ViewGroup, settings: CompanionSettings) {
        if (!settings.enabled || !settings.projectsEnabled || !settings.replaceNotebooks) return
        val section = inlineSection ?: return
        val sb = UiNodeInspector.findSidebarSectionBounds(drawerContainer) ?: return
        val nbTop = sb.notebooksTop
        if (nbTop == null) {
            if (section.visibility != View.GONE) section.visibility = View.GONE
            return
        }

        val containerLoc = IntArray(2)
        drawerContainer.getLocationOnScreen(containerLoc)
        val drawerTop = containerLoc[1]
        val drawerH = drawerContainer.height
        if (drawerH <= 0) return

        val viewportTop = ((sb.headerBottom - drawerTop) + dp(8f)).coerceAtLeast(dp(96f))
        val viewportBottom = if (sb.footerTop < Int.MAX_VALUE) {
            (sb.footerTop - drawerTop - dp(12f)).coerceAtMost(drawerH - dp(80f))
        } else {
            drawerH - dp(92f)
        }

        val rawTop = nbTop - drawerTop - dp(8f)
        val rawBottom = when {
            sb.allHeaderTop != null && sb.allHeaderTop > nbTop -> sb.allHeaderTop - drawerTop - dp(6f)
            else -> rawTop + (lastInlineHeightPx.takeIf { it > 0 } ?: dp(180f))
        }
        val heightPx = (rawBottom - rawTop).coerceAtLeast(dp(110f))

        // Completely scrolled above header or below footer
        if (rawTop + heightPx <= viewportTop || rawTop >= viewportBottom) {
            if (section.visibility != View.GONE) section.visibility = View.GONE
            return
        }

        if (kotlin.math.abs(lastInlineHeightPx - heightPx) > 4) {
            lastInlineHeightPx = heightPx
            val lp = (section.layoutParams as? FrameLayout.LayoutParams)
                ?: FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, heightPx, Gravity.TOP)
            lp.topMargin = 0
            lp.height = heightPx
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT
            section.layoutParams = lp
        }

        section.translationY = rawTop.toFloat()

        // Clip cleanly so it never draws over the top "Gemini" bar or bottom "Adam/Settings" footer
        val clipTop = (viewportTop - rawTop).coerceAtLeast(0)
        val clipBottom = (viewportBottom - rawTop).coerceAtMost(heightPx)
        if (clipTop > 0 || clipBottom < heightPx) {
            section.clipBounds = android.graphics.Rect(0, clipTop, drawerContainer.width, clipBottom)
        } else if (section.clipBounds != null) {
            section.clipBounds = null
        }

        if (section.visibility != View.VISIBLE) {
            section.visibility = View.VISIBLE
            section.bringToFront()
        }
    }

    private fun attachInlineOverNotebooks(
        drawerContainer: ViewGroup,
        drawerNodes: List<UiNodeSnapshot>,
        settings: CompanionSettings,
    ) {
        ensureInlineSectionView(drawerContainer)
        renderInlineProjects(settings, force = false)
        syncScrollFrame(drawerContainer, settings)
    }

    private fun ensureInlineSectionView(drawerContainer: ViewGroup): LinearLayout {
        inlineSection?.let { existing ->
            if (existing.parent !== drawerContainer) {
                (existing.parent as? ViewGroup)?.removeView(existing)
                drawerContainer.addView(existing)
            }
            return existing
        }

        val dark = isDarkTheme()
        val mutedText = if (dark) Color.parseColor("#9AA0A6") else Color.parseColor("#5F6368")

        val section = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(sidebarBgColor())
            setPadding(dp(28f), dp(6f), dp(22f), dp(4f))
            elevation = 0f
            isClickable = true // Prevent touches from passing through to hidden Notebooks rows
        }

        // Native-matched section header ("Projects" + subtle "+" & "⋯")
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(4f) }
        }

        val titleTv = TextView(activity).apply {
            text = "Projects"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(mutedText)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        fun makeHeaderIcon(symbol: String, desc: String, onClick: () -> Unit): TextView = TextView(activity).apply {
            text = symbol
            contentDescription = desc
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(mutedText)
            gravity = Gravity.CENTER
            setPadding(dp(8f), dp(2f), dp(8f), dp(2f))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

        header.addView(titleTv)
        header.addView(makeHeaderIcon("+", "New project") { showCreateOrRenameSheet(null) })
        header.addView(makeHeaderIcon("⋯", "Projects options & WebDAV") { showProjectsMenuSheet() })
        section.addView(header)

        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            isVerticalScrollBarEnabled = false
        }
        val listContent = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(listContent)
        section.addView(scroll)

        section.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(160f),
            Gravity.TOP,
        )
        drawerContainer.addView(section)
        inlineSection = section
        inlineListContent = listContent
        return section
    }

    private fun renderInlineProjects(settings: CompanionSettings, force: Boolean) {
        val list = inlineListContent ?: return
        val state = CompanionBridge.loadProjects(activity)
        val sig = "${isDarkTheme()}:${state.toJsonString()}"
        if (!force && sig == lastRenderedSig) return
        lastRenderedSig = sig

        list.removeAllViews()
        val dark = isDarkTheme()
        val textPrimary = if (dark) Color.parseColor("#E3E3E3") else Color.parseColor("#1F1F1F")
        val textSecondary = if (dark) Color.parseColor("#9AA0A6") else Color.parseColor("#5F6368")

        // Native-style "+ New project" row (mirrors "+ New notebook")
        if (state.projects.isEmpty()) {
            val newRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(10f), 0, dp(10f))
                isClickable = true
                setOnClickListener { showCreateOrRenameSheet(null) }
            }
            newRow.addView(TextView(activity).apply {
                text = "+"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
                setTextColor(textPrimary)
                layoutParams = LinearLayout.LayoutParams(dp(26f), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(14f)
                }
            })
            newRow.addView(TextView(activity).apply {
                text = "New project"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                setTextColor(textPrimary)
            })
            list.addView(newRow)
            return
        }

        for (proj in state.projects) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(9f), 0, dp(9f))
                isClickable = true
                setOnClickListener {
                    val updated = CompanionBridge.loadProjects(activity)
                        .updateProject(proj.id, collapsed = !proj.collapsed)
                    CompanionBridge.saveProjects(activity, updated)
                    renderInlineProjects(settings, force = true)
                }
                setOnLongClickListener {
                    showFolderOptionsSheet(proj)
                    true
                }
            }

            val dot = View(activity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(10f), dp(10f)).apply {
                    marginStart = dp(4f)
                    marginEnd = dp(16f)
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor(proj.color))
                }
            }

            val nameTv = TextView(activity).apply {
                text = proj.name
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                setTextColor(textPrimary)
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            val countTv = TextView(activity).apply {
                text = "${proj.items.size}"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(textSecondary)
                setPadding(dp(8f), 0, dp(6f), 0)
            }

            val moreBtn = TextView(activity).apply {
                text = "⋯"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(textSecondary)
                setPadding(dp(6f), dp(2f), 0, dp(2f))
                setOnClickListener { showFolderOptionsSheet(proj) }
            }

            row.addView(dot)
            row.addView(nameTv)
            row.addView(countTv)
            row.addView(moreBtn)
            list.addView(row)

            if (!proj.collapsed) {
                for (item in proj.items) {
                    val chatRow = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(30f), dp(6f), 0, dp(6f))
                        isClickable = true
                        setOnClickListener { openProjectChat(item.convId, item.title) }
                    }
                    chatRow.addView(TextView(activity).apply {
                        text = item.title
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                        setTextColor(textSecondary)
                        maxLines = 1
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    list.addView(chatRow)
                }
            }
        }
    }

    private fun attachFallbackChip(drawerContainer: ViewGroup) {
        val chip = fallbackChip ?: TextView(activity).apply {
            val dark = isDarkTheme()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(if (dark) Color.parseColor("#C4C7C5") else Color.parseColor("#444746"))
            setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
            background = GradientDrawable().apply {
                setColor(if (dark) Color.parseColor("#282A2C") else Color.parseColor("#E9EEF6"))
                cornerRadius = dp(99f).toFloat()
            }
            elevation = 0f
            isClickable = true
            setOnClickListener { showProjectsManagerBottomSheet() }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ).apply { topMargin = dp(56f) }
            drawerContainer.addView(this)
        }.also { fallbackChip = it }

        if (chip.parent !== drawerContainer) {
            (chip.parent as? ViewGroup)?.removeView(chip)
            drawerContainer.addView(chip)
        }
        val count = CompanionBridge.loadProjects(activity).projects.size
        val label = if (count > 0) "Projects · $count" else "Projects"
        if (chip.text?.toString() != label) chip.text = label
        if (chip.visibility != View.VISIBLE) {
            chip.visibility = View.VISIBLE
            chip.bringToFront()
        }
    }

    private fun showProjectsManagerBottomSheet() {
        val state = CompanionBridge.loadProjects(activity)
        GeminiSheetHelper.showBottomSheet(activity, "Projects", "${state.projects.size} folders") { dialog, body, p ->
            if (state.projects.isEmpty()) {
                body.addView(TextView(activity).apply {
                    text = "No projects yet. Create one or sync via WebDAV."
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    setTextColor(p.textSecondary)
                    setPadding(0, dp(4f), 0, dp(14f))
                })
            } else {
                for (proj in state.projects) {
                    body.addView(GeminiSheetHelper.makeSheetListRow(
                        activity,
                        proj.name,
                        p,
                        trailing = "${proj.items.size} chats",
                    ) {
                        dialog.dismiss()
                        showFolderOptionsSheet(proj)
                    })
                }
            }
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(6f)
                }
            }
            row.addView(GeminiSheetHelper.makePillButton(activity, "+ New project", p, primary = true) {
                dialog.dismiss()
                showCreateOrRenameSheet(null)
            }.apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8f) } })
            row.addView(GeminiSheetHelper.makePillButton(activity, "WebDAV & Sync", p) {
                dialog.dismiss()
                showWebDavSheet()
            }.apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
            body.addView(row)
        }
    }

    private fun showProjectsMenuSheet() {
        val settings = CompanionBridge.loadSettings(activity)
        GeminiSheetHelper.showBottomSheet(activity, "Projects", "Sync & display options") { dialog, body, p ->
            body.addView(GeminiSheetHelper.makeSheetListRow(
                activity,
                "WebDAV Sync",
                p,
                trailing = if (settings.hasValidWebDav) "Configured" else "Set up",
            ) {
                dialog.dismiss()
                showWebDavSheet()
            })
            if (settings.hasValidWebDav) {
                body.addView(GeminiSheetHelper.makeSheetListRow(activity, "Sync WebDAV now", p) {
                    dialog.dismiss()
                    triggerWebDavSync(settings, showToast = true)
                })
            }
            body.addView(GeminiSheetHelper.makeSheetListRow(
                activity,
                "Replace Notebooks section",
                p,
                trailing = if (settings.replaceNotebooks) "ON" else "OFF",
            ) {
                val next = settings.copy(replaceNotebooks = !settings.replaceNotebooks)
                CompanionBridge.saveSettings(activity, next)
                onSettingsChanged(next)
                dialog.dismiss()
            })
            body.addView(GeminiSheetHelper.makeSheetListRow(activity, "Copy Projects JSON", p) {
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Gemini Projects", CompanionBridge.loadProjects(activity).toJsonString(2)))
                Toast.makeText(activity, "Copied Projects JSON", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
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
                    renderInlineProjects(settings, force = true)
                    Toast.makeText(activity, "Imported ${incoming.projects.size} projects", Toast.LENGTH_SHORT).show()
                }
                dialog.dismiss()
            })
        }
    }

    private fun showWebDavSheet() {
        val settings = CompanionBridge.loadSettings(activity)
        GeminiSheetHelper.showBottomSheet(
            activity,
            "WebDAV Sync",
            "Shares gemini-projects.json with desktop Gemini Companion",
        ) { dialog, body, p ->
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
                dialog.dismiss()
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
                dialog.dismiss()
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
                        renderInlineProjects(updatedSettings, force = true)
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

    private fun showFolderOptionsSheet(proj: ProjectFolder) {
        val settings = CompanionBridge.loadSettings(activity)
        GeminiSheetHelper.showBottomSheet(activity, proj.name, "${proj.items.size} conversations") { dialog, body, p ->
            body.addView(GeminiSheetHelper.makeSheetListRow(activity, "Add chats from sidebar", p) {
                dialog.dismiss()
                showAddChatsSheet(proj)
            })
            body.addView(GeminiSheetHelper.makeSheetListRow(activity, "Rename / Change color", p) {
                dialog.dismiss()
                showCreateOrRenameSheet(proj)
            })
            body.addView(GeminiSheetHelper.makeSheetListRow(activity, "Delete project", p, danger = true) {
                val next = CompanionBridge.loadProjects(activity).deleteProject(proj.id)
                CompanionBridge.saveProjects(activity, next)
                renderInlineProjects(settings, force = true)
                if (settings.hasValidWebDav && settings.webdavAutoSync) triggerWebDavSync(settings, false)
                dialog.dismiss()
            })
        }
    }

    private fun showAddChatsSheet(proj: ProjectFolder) {
        val candidates = LinkedHashSet<String>()
        if (latestCurrentChatTitle.isNotBlank()) candidates.add(latestCurrentChatTitle)
        candidates.addAll(latestSidebarTitles)
        if (candidates.isEmpty()) {
            Toast.makeText(activity, "No sidebar conversations visible yet", Toast.LENGTH_SHORT).show()
            return
        }
        val items = candidates.toList()
        val selected = HashSet<String>(proj.items.map { it.title.lowercase() })
        val settings = CompanionBridge.loadSettings(activity)

        GeminiSheetHelper.showBottomSheet(activity, "Add chats to ${proj.name}") { dialog, body, p ->
            for (title in items) {
                val key = title.lowercase()
                var isChecked = selected.contains(key)
                val row = GeminiSheetHelper.makeSheetListRow(
                    activity,
                    title,
                    p,
                    trailing = if (isChecked) "✓" else "",
                ) {}
                val trailingTv = row.getChildAt(row.childCount - 1) as? TextView
                row.setOnClickListener {
                    isChecked = !isChecked
                    if (isChecked) selected.add(key) else selected.remove(key)
                    trailingTv?.text = if (isChecked) "✓" else ""
                }
                body.addView(row)
            }
            val saveBtn = GeminiSheetHelper.makePillButton(activity, "Save", p, primary = true) {
                var state = CompanionBridge.loadProjects(activity)
                for (title in items) {
                    val cid = if (title == latestCurrentChatTitle && latestCurrentConvId.isNotBlank()) latestCurrentConvId else null
                    if (selected.contains(title.lowercase())) {
                        state = state.assignChat(proj.id, cid, title)
                    } else if (proj.items.any { it.title.equals(title, ignoreCase = true) }) {
                        state = state.removeChat(cid, title)
                    }
                }
                CompanionBridge.saveProjects(activity, state)
                renderInlineProjects(settings, force = true)
                if (settings.hasValidWebDav && settings.webdavAutoSync) triggerWebDavSync(settings, false)
                dialog.dismiss()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(8f)
                }
            }
            body.addView(saveBtn)
        }
    }

    private fun showCreateOrRenameSheet(existing: ProjectFolder?) {
        val settings = CompanionBridge.loadSettings(activity)
        var selectedColor = existing?.color ?: ProjectPalette.pick(null, CompanionBridge.loadProjects(activity).projects.size)
        GeminiSheetHelper.showBottomSheet(
            activity,
            if (existing == null) "New project" else "Edit project",
        ) { dialog, body, p ->
            val input = GeminiSheetHelper.makeOutlinedInput(
                activity,
                "Project name (e.g. Conduit, VPS)",
                existing?.name.orEmpty(),
                p,
            )
            body.addView(input)

            val colorRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(4f); bottomMargin = dp(16f) }
            }
            val swatches = mutableListOf<View>()
            for (hex in ProjectPalette.COLORS) {
                val sw = View(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(26f), dp(26f)).apply { marginEnd = dp(10f) }
                    tag = hex
                    isClickable = true
                    fun styleSwatch(active: Boolean) {
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(Color.parseColor(hex))
                            if (active) setStroke(dp(2.5f), p.textPrimary)
                        }
                    }
                    styleSwatch(hex == selectedColor)
                    setOnClickListener {
                        selectedColor = hex
                        swatches.forEach { s ->
                            val c = s.tag as String
                            s.background = GradientDrawable().apply {
                                shape = GradientDrawable.OVAL
                                setColor(Color.parseColor(c))
                                if (c == selectedColor) setStroke(dp(2.5f), p.textPrimary)
                            }
                        }
                    }
                }
                swatches.add(sw)
                colorRow.addView(sw)
            }
            body.addView(colorRow)

            val btnRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            btnRow.addView(GeminiSheetHelper.makePillButton(activity, "Cancel", p) {
                dialog.dismiss()
            }.apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8f) } })
            btnRow.addView(GeminiSheetHelper.makePillButton(activity, if (existing == null) "Create" else "Save", p, primary = true) {
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) return@makePillButton
                val cur = CompanionBridge.loadProjects(activity)
                val next = if (existing == null) {
                    cur.createProject(name, selectedColor).first
                } else {
                    cur.updateProject(existing.id, name = name, color = selectedColor)
                }
                CompanionBridge.saveProjects(activity, next)
                renderInlineProjects(settings, force = true)
                if (settings.hasValidWebDav && settings.webdavAutoSync) triggerWebDavSync(settings, false)
                dialog.dismiss()
            }.apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
            body.addView(btnRow)
        }
    }
}
