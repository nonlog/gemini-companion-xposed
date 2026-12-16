package dev.nonlog.geminicompanion.xposed

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.widget.EditText
import dev.nonlog.geminicompanion.model.CompanionSettings
import dev.nonlog.geminicompanion.storage.CompanionBridge
import dev.nonlog.geminicompanion.storage.CompanionProvider
import java.lang.ref.WeakReference

class GeminiOverlayController(
    private val activity: Activity,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var settings: CompanionSettings = CompanionSettings()
    private val projectsOverlay = SidebarProjectsOverlay(activity, mainHandler) { updated ->
        settings = updated
        NativeRobinHooks.notifyStateChanged(activity)
        scheduleSync(delayMs = 40L)
    }
    private val quotaOverlay = QuotaCardOverlay(activity, mainHandler) { updated ->
        settings = updated
        NativeRobinHooks.notifyStateChanged(activity)
        scheduleSync(delayMs = 40L)
    }
    private val autoHighController = AutoHighController(activity, mainHandler)
    private val quickMentionOverlay = QuickMentionOverlay(activity, mainHandler) { updated ->
        settings = updated
        NativeRobinHooks.notifyStateChanged(activity)
        scheduleSync(delayMs = 40L)
    }

    private var attached = false
    private var destroyed = false
    private var syncPending = false
    private var quickMentionSyncPending = false
    private var lastDrawerOpen: Boolean? = null
    private var lastResumeAtMs: Long = 0L
    private var activePreDrawDrawer: ViewGroup? = null
    private var activePreDrawRoot: View? = null
    private var lastFocusedComposerEditRef: WeakReference<EditText>? = null
    private var lastComposerFocusAtMs: Long = 0L
    private var lastAttachmentsVisible: Boolean = false
    private var cachedAttachmentsViewId: Int = -1
    private var cachedStopComposeViewId: Int = -1
    private var cachedStopButtonViewId: Int = -1
    @Volatile
    private var projectsHeaderBounds: Rect? = null
    private var wrappedWindowCallback: Window.Callback? = null
    private var headerLongPressDownX: Float = 0f
    private var headerLongPressDownY: Float = 0f
    private var headerLongPressRunnable: Runnable? = null

    private val preDrawListener = ViewTreeObserver.OnPreDrawListener {
        val d = activePreDrawDrawer
        if (!destroyed && d != null && settings.enabled) {
            val drawerShowing = d.visibility == View.VISIBLE && d.childCount > 0 && d.alpha > 0.01f && (d.width <= 0 || d.translationX > -(d.width * 0.95f))
            if (drawerShowing) {
                if (lastDrawerOpen != true && !syncPending) {
                    scheduleSync(delayMs = 16L)
                }
                if (settings.quotaCardEnabled) {
                    quotaOverlay.syncPreDrawFrame(d, settings)
                }
                if (lastDrawerOpen == true && !NativeRobinHooks.isSideNavHookActive && settings.replaceNotebooks) {
                    projectsOverlay.syncScrollFrame(d, settings)
                }
            } else {
                if (lastDrawerOpen == true && !syncPending) {
                    scheduleSync(delayMs = 16L)
                }
                quotaOverlay.hide()
            }
        }
        true
    }

    private val layoutListener = ViewTreeObserver.OnGlobalLayoutListener {
        val d = activePreDrawDrawer?.takeIf { it.isAttachedToWindow }
        val decor = activity.window?.decorView
        val nowMs = SystemClock.uptimeMillis()
        val currentEdit = activity.currentFocus as? EditText
        if (currentEdit != null && currentEdit.isAttachedToWindow && lastDrawerOpen != true) {
            lastFocusedComposerEditRef = WeakReference(currentEdit)
            lastComposerFocusAtMs = nowMs
        }

        // Guard against cursor/focus loss when pasting an image into the composer:
        // when assistant_robin_input_collapsed_attachments transitions GONE -> VISIBLE right
        // after the user focused the composer EditText, restore blinking cursor + focus once.
        val attachmentsVisible = isComposerAttachmentsVisible(decor)
        if (attachmentsVisible && !lastAttachmentsVisible && lastDrawerOpen != true) {
            val recentEdit = lastFocusedComposerEditRef?.get()
            if (recentEdit != null && recentEdit.isAttachedToWindow && (nowMs - lastComposerFocusAtMs) <= 2000L) {
                restoreComposerCursor(recentEdit)
            }
        }
        lastAttachmentsVisible = attachmentsVisible

        // CRITICAL: While the sidebar is closed and native ViewModel hooks are active, do ZERO
        // layout-driven sync or AccessibilityNodeProvider polling so Compose BasicTextField
        // and Gboard IME focus are never disturbed during typing!
        val typingInComposer = currentEdit != null && lastDrawerOpen != true
        val drawerClosedFastPath = d != null && (d.visibility != View.VISIBLE || (d.width > 0 && d.translationX <= -(d.width * 0.95f))) && lastDrawerOpen == false &&
            NativeRobinHooks.isQuotaHookActive && NativeRobinHooks.isAutoHighHookActive
        if (typingInComposer || drawerClosedFastPath) {
            if (settings.enabled && settings.quickMentionEnabled && !quickMentionSyncPending && !quickMentionOverlay.isAttachedToLiveActionBar(decor)) {
                quickMentionSyncPending = true
                mainHandler.post {
                    quickMentionSyncPending = false
                    if (!destroyed && !activity.isFinishing) {
                        quickMentionOverlay.attachOrUpdate(activity.window?.decorView, settings)
                    }
                }
            }
            return@OnGlobalLayoutListener
        }
        scheduleSync(delayMs = 140L)
    }

    private fun isComposerAttachmentsVisible(decor: View?): Boolean {
        if (decor == null) return false
        if (cachedAttachmentsViewId < 0) {
            cachedAttachmentsViewId = decor.resources.getIdentifier(
                "assistant_robin_input_collapsed_attachments",
                "id",
                decor.context.packageName,
            )
        }
        val id = cachedAttachmentsViewId
        if (id == 0) return false
        val queue = ArrayDeque<View>()
        queue.add(decor)
        while (queue.isNotEmpty()) {
            val v = queue.removeFirst()
            if (v.id == id && v.isAttachedToWindow && v.visibility == View.VISIBLE && v.isShown) {
                return true
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) queue.add(v.getChildAt(i))
            }
        }
        return false
    }

    private fun restoreComposerCursor(editText: EditText) {
        val applyRestore = Runnable {
            runCatching {
                if (!destroyed && !activity.isFinishing && lastDrawerOpen != true &&
                    editText.isAttachedToWindow && editText.isShown
                ) {
                    editText.isCursorVisible = true
                    if (!editText.hasFocus()) {
                        editText.requestFocus()
                    }
                    val len = editText.text?.length ?: 0
                    if (editText.selectionStart < 0) {
                        editText.setSelection(len)
                    }
                }
            }
        }
        editText.post(applyRestore)
        mainHandler.postDelayed(applyRestore, 120L)
    }

    private fun isActiveChatStopButtonVisible(decor: View): Boolean {
        if (cachedStopComposeViewId < 0) {
            cachedStopComposeViewId = decor.resources.getIdentifier(
                "assistant_robin_stop_icon_button_compose",
                "id",
                decor.context.packageName,
            )
        }
        if (cachedStopButtonViewId < 0) {
            cachedStopButtonViewId = decor.resources.getIdentifier(
                "assistant_robin_stop_icon_button",
                "id",
                decor.context.packageName,
            )
        }
        val composeId = cachedStopComposeViewId
        val btnId = cachedStopButtonViewId
        if (composeId == 0 && btnId == 0) return false
        val queue = ArrayDeque<View>()
        queue.add(decor)
        while (queue.isNotEmpty()) {
            val v = queue.removeFirst()
            if ((composeId != 0 && v.id == composeId) || (btnId != 0 && v.id == btnId)) {
                if (v.isAttachedToWindow && v.visibility == View.VISIBLE && v.width > 0 && v.height > 0 && v.alpha > 0.05f) {
                    return true
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) queue.add(v.getChildAt(i))
            }
        }
        return false
    }

    private val syncRunnable = Runnable {
        syncPending = false
        if (!destroyed && !activity.isFinishing) {
            performSync()
        }
    }

    private val settingsPushReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (destroyed || activity.isFinishing) return
            if (intent?.action != CompanionProvider.ACTION_PUSH_SETTINGS) return
            val json = intent.getStringExtra(CompanionProvider.EXTRA_JSON) ?: return
            val ts = intent.getLongExtra(CompanionProvider.EXTRA_UPDATED_AT, System.currentTimeMillis())
            if (CompanionBridge.applyPushedSettingsFromModule(activity, json, ts)) {
                settings = CompanionSettings.fromJsonString(json)
                NativeRobinHooks.notifyStateChanged(activity)
                scheduleSync(delayMs = 40L)
            }
        }
    }

    private fun bindNativeCallbacks() {
        NativeRobinHooks.appContext = activity.applicationContext ?: activity
        NativeRobinHooks.onNewProjectClicked = {
            if (!destroyed && !activity.isFinishing) {
                projectsOverlay.showCreateOrRenameSheet(null)
            }
        }
        NativeRobinHooks.onProjectFolderClicked = { projectId ->
            if (!destroyed && !activity.isFinishing) {
                projectsOverlay.toggleProjectCollapsed(projectId)
            }
        }
        NativeRobinHooks.onProjectFolderLongClicked = { projectId ->
            if (!destroyed && !activity.isFinishing) {
                projectsOverlay.showFolderOptionsById(projectId)
            }
        }
        NativeRobinHooks.onMoveThreadRequested = { rawThreadId, title ->
            if (!destroyed && !activity.isFinishing) {
                projectsOverlay.showMoveChatToProjectSheet(rawThreadId, title)
            }
        }
        NativeRobinHooks.onRemoveThreadFromProject = { rawThreadId, title ->
            if (!destroyed && !activity.isFinishing) {
                projectsOverlay.removeChatFromProject(rawThreadId, title)
            }
        }
        NativeRobinHooks.onUnindexedChatClicked = { title ->
            if (!destroyed && !activity.isFinishing) {
                projectsOverlay.openUnindexedChat(title)
            }
        }
        NativeRobinHooks.onMoreNavClicked = {
            if (!destroyed && !activity.isFinishing) {
                projectsOverlay.showMoreNavSheet()
            }
        }
        NativeRobinHooks.onActiveThreadChanged = { convId, title ->
            if (!destroyed && !activity.isFinishing) {
                projectsOverlay.onActiveThreadChanged(convId, title)
            }
        }
        NativeRobinHooks.onAutoRenameCandidate = { normId, rawId, currentTitle, firstPrompt ->
            if (!destroyed && !activity.isFinishing) {
                projectsOverlay.triggerAiRenameForThread(normId, rawId, currentTitle, firstPrompt, force = false)
            }
        }
        NativeRobinHooks.onAiRenameThreadRequested = { rawId, currentTitle ->
            if (!destroyed && !activity.isFinishing) {
                val normId = dev.nonlog.geminicompanion.model.ProjectStoreState.normalizeConvId(rawId)
                val prompt = NativeRobinHooks.getCapturedPromptForConv(normId)
                projectsOverlay.triggerAiRenameForThread(normId, rawId, currentTitle, prompt, force = true)
            }
        }
        NativeRobinHooks.onPendingNewChatAssigned = { _, projectName, _, _ ->
            if (!destroyed && !activity.isFinishing) {
                projectsOverlay.onPendingNewChatAssigned(projectName)
            }
        }
        NativeRobinHooks.onFooterAccountObserved = { _, _ ->
            if (!destroyed && !activity.isFinishing) {
                syncActiveAccount(notifyIfChanged = true)
            }
        }
        NativeRobinHooks.onProjectsMigrated = {
            if (!destroyed && !activity.isFinishing) {
                projectsOverlay.triggerSyncIfConfigured()
            }
        }
        NativeRobinHooks.onQuotaCaptured = { snap ->
            if (!destroyed && !activity.isFinishing) {
                quotaOverlay.onQuotaUpdated(snap)
            }
        }
        NativeRobinHooks.onIsTaskModeActive = {
            val decor = activity.window?.decorView
            if (decor != null && !destroyed) {
                val nodes = UiNodeInspector.collectNodes(decor, maxNodes = 120)
                autoHighController.detectWorkspaceMode(nodes) == "task"
            } else {
                false
            }
        }
        NativeRobinHooks.onIsActiveChatGenerating = {
            val decor = activity.window?.decorView
            decor != null && !destroyed && isActiveChatStopButtonVisible(decor)
        }
    }

    fun attach() {
        if (attached) return
        attached = true
        syncActiveAccount(notifyIfChanged = false)
        settings = CompanionBridge.loadSettings(activity)
        bindNativeCallbacks()
        NativeRobinHooks.refreshCache(activity)
        quotaOverlay.loadInitial()
        activity.intent?.dataString?.let { data ->
            projectsOverlay.updateCurrentChatContext(convId = data, title = null)
        }
        runCatching {
            val filter = IntentFilter(CompanionProvider.ACTION_PUSH_SETTINGS)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                activity.registerReceiver(settingsPushReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                activity.registerReceiver(settingsPushReceiver, filter)
            }
        }
        runCatching {
            activity.window?.decorView?.viewTreeObserver?.addOnGlobalLayoutListener(layoutListener)
        }
        installHeaderLongPressObserver()
        mainHandler.postDelayed({
            if (!destroyed && !activity.isFinishing && settings.enabled && settings.quotaCardEnabled) {
                NativeRobinHooks.triggerBackgroundQuotaRefresh(activity, force = false)
            }
        }, 1800L)
        scheduleSync(delayMs = 260L)
    }

    fun onResume() {
        val now = System.currentTimeMillis()
        if (now - lastResumeAtMs < 600L) return
        lastResumeAtMs = now
        val prevSettings = settings
        syncActiveAccount(notifyIfChanged = true)
        settings = CompanionBridge.loadSettings(activity)
        bindNativeCallbacks()
        if (settings != prevSettings) {
            NativeRobinHooks.notifyStateChanged(activity)
        }
        if (settings.enabled && settings.quotaCardEnabled) {
            mainHandler.postDelayed({
                if (!destroyed && !activity.isFinishing) {
                    NativeRobinHooks.triggerBackgroundQuotaRefresh(activity, force = false)
                }
            }, 900L)
        }
        scheduleSync(delayMs = 180L)
    }

    fun detach() {
        destroyed = true
        mainHandler.removeCallbacks(syncRunnable)
        cancelHeaderLongPress()
        restoreWindowCallback()
        detachPreDrawListener()
        runCatching { activity.unregisterReceiver(settingsPushReceiver) }
        runCatching {
            activity.window?.decorView?.viewTreeObserver?.removeOnGlobalLayoutListener(layoutListener)
        }
        quotaOverlay.hide()
        projectsOverlay.hide()
        quickMentionOverlay.hide()
    }

    private fun attachPreDrawListener(drawer: ViewGroup) {
        val root = activity.window?.decorView ?: drawer
        if (activePreDrawDrawer === drawer && activePreDrawRoot === root) return
        detachPreDrawListener()
        activePreDrawDrawer = drawer
        activePreDrawRoot = root
        runCatching { root.viewTreeObserver?.addOnPreDrawListener(preDrawListener) }
    }

    private fun detachPreDrawListener() {
        val prevRoot = activePreDrawRoot
        activePreDrawDrawer = null
        activePreDrawRoot = null
        if (prevRoot != null) {
            runCatching { prevRoot.viewTreeObserver?.removeOnPreDrawListener(preDrawListener) }
        }
    }

    private fun scheduleSync(delayMs: Long) {
        if (destroyed || syncPending) return
        syncPending = true
        mainHandler.postDelayed(syncRunnable, delayMs)
    }

    private fun performSync() {
        syncActiveAccount(notifyIfChanged = true)
        val decor = activity.window?.decorView ?: return
        if (!settings.enabled) {
            quotaOverlay.hide()
            projectsOverlay.hide()
            quickMentionOverlay.hide()
            return
        }

        val drawer = UiNodeInspector.findViewByResourceName(
            decor,
            "assistant_robin_side_nav_host_drawer_container",
        ) as? ViewGroup

        val drawerNodes = if (drawer != null && drawer.visibility == View.VISIBLE && drawer.childCount > 0) {
            UiNodeInspector.collectNodes(drawer, maxNodes = 550)
        } else {
            emptyList()
        }

        val drawerOpen = drawer != null && drawerNodes.any {
            it.contentDesc.equals("Close sidebar", ignoreCase = true) ||
                it.contentDesc.equals("Settings", ignoreCase = true) ||
                it.text.equals("New chat", ignoreCase = true) ||
                it.text.equals("Notebooks", ignoreCase = true) ||
                it.text.equals("Projects", ignoreCase = true)
        }

        if (lastDrawerOpen != drawerOpen) {
            lastDrawerOpen = drawerOpen
            android.util.Log.i(
                "GeminiCompanion",
                "Drawer state changed: open=$drawerOpen nativeSideNav=${NativeRobinHooks.isSideNavHookActive} nodes=${drawerNodes.size}",
            )
            if (drawerOpen) {
                syncActiveAccount(notifyIfChanged = true)
                NativeRobinHooks.onDrawerOpened(activity)
                if (settings.quotaCardEnabled) {
                    NativeRobinHooks.triggerBackgroundQuotaRefresh(activity, force = false)
                }
                // Follow-up sync passes once IME dismiss & drawer slide animations completely settle
                mainHandler.postDelayed({ if (!destroyed && !activity.isFinishing) performSync() }, 180L)
                mainHandler.postDelayed({ if (!destroyed && !activity.isFinishing) performSync() }, 420L)
            }
        }

        if (drawer != null) {
            attachPreDrawListener(drawer)
        }
        quickMentionOverlay.setDrawerOpen(drawerOpen)
        if (drawer != null && drawerOpen) {
            val headerNode = drawerNodes.firstOrNull {
                it.text.equals("Projects", ignoreCase = true) && !it.bounds.isEmpty
            }
            projectsHeaderBounds = headerNode?.bounds?.let { Rect(it) }
            quotaOverlay.attachOrUpdate(drawer, drawerNodes, settings, drawerVisible = true)
            projectsOverlay.attachOrUpdate(drawer, drawerNodes, settings, drawerVisible = true)
        } else {
            projectsHeaderBounds = null
            cancelHeaderLongPress()
            if (drawer == null) detachPreDrawListener()
            quotaOverlay.hide()
            projectsOverlay.hide()
            quickMentionOverlay.attachOrUpdate(decor, settings)
            trackComposerDraft(decor)

            // Only fall back to AccessibilityNodeProvider scanning on decorView if native ViewModel
            // hooks failed to install; otherwise NEVER touch Compose semantics on the chat screen!
            if (!NativeRobinHooks.isQuotaHookActive || !NativeRobinHooks.isAutoHighHookActive) {
                val allNodes = UiNodeInspector.collectNodes(decor, maxNodes = 180)
                if (!NativeRobinHooks.isQuotaHookActive) {
                    quotaOverlay.onNativeUsageNodesObserved(allNodes)
                }
                if (!NativeRobinHooks.isAutoHighHookActive) {
                    autoHighController.maybeEnsureHigh(decor, settings, drawerVisible = false)
                }
            }
        }
    }

    @Volatile
    private var lastObservedComposerDraft: String = ""

    private fun trackComposerDraft(decor: View) {
        if (!settings.hasValidAutoRename) return
        val et = findVisibleComposerEditText(decor) ?: return
        val cur = et.text?.toString()?.trim().orEmpty()
        if (cur.length >= 4) {
            lastObservedComposerDraft = cur
        } else if (cur.isEmpty() && lastObservedComposerDraft.length >= 4) {
            NativeRobinHooks.recordSentPrompt(lastObservedComposerDraft)
            lastObservedComposerDraft = ""
        }
    }

    private fun findVisibleComposerEditText(root: View): EditText? {
        val queue = ArrayDeque<View>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 180) {
            val v = queue.removeFirst()
            visited++
            if (v is EditText && v.isShown && v.width > 120 && v.height > 24) {
                return v
            }
            if (v is ViewGroup && v.visibility == View.VISIBLE) {
                for (i in 0 until v.childCount) queue.add(v.getChildAt(i))
            }
        }
        return null
    }

    @Volatile
    private var cachedAccountDataMtime: Long = -1L

    @Volatile
    private var cachedAccountDataLen: Long = -1L

    @Volatile
    private var cachedAccountDir: RobinDexResolver.TikTokAccountDirectory = RobinDexResolver.TikTokAccountDirectory()

    @Volatile
    private var cachedTngAccountMtime: Long = -1L

    @Volatile
    private var cachedTngAccountLen: Long = -1L

    @Volatile
    private var cachedTngAccountEmail: String = ""

    private fun cancelHeaderLongPress() {
        headerLongPressRunnable?.let { mainHandler.removeCallbacks(it) }
        headerLongPressRunnable = null
    }

    private fun installHeaderLongPressObserver() {
        val win = activity.window ?: return
        val orig = win.callback ?: return
        if (wrappedWindowCallback != null) return
        wrappedWindowCallback = orig
        val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop.toFloat()
        val padPx = (10f * activity.resources.displayMetrics.density).toInt()
        val proxy = java.lang.reflect.Proxy.newProxyInstance(
            Window.Callback::class.java.classLoader,
            arrayOf(Window.Callback::class.java),
        ) { _, method, args ->
            if (method.name == "dispatchTouchEvent" && args != null && args.size == 1 && args[0] is MotionEvent) {
                val ev = args[0] as MotionEvent
                if (!destroyed && lastDrawerOpen == true && settings.enabled && settings.projectsEnabled) {
                    val b = projectsHeaderBounds
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            cancelHeaderLongPress()
                            if (b != null &&
                                ev.rawX >= (b.left - padPx) && ev.rawX <= (b.right + padPx * 6) &&
                                ev.rawY >= (b.top - padPx) && ev.rawY <= (b.bottom + padPx)
                            ) {
                                headerLongPressDownX = ev.rawX
                                headerLongPressDownY = ev.rawY
                                val r = Runnable {
                                    headerLongPressRunnable = null
                                    if (!destroyed && !activity.isFinishing && lastDrawerOpen == true) {
                                        runCatching {
                                            activity.window?.decorView?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                        }
                                        projectsOverlay.showProjectsMenuSheet()
                                    }
                                }
                                headerLongPressRunnable = r
                                mainHandler.postDelayed(r, 450L)
                            }
                        }
                        MotionEvent.ACTION_MOVE -> {
                            if (headerLongPressRunnable != null) {
                                val dx = kotlin.math.abs(ev.rawX - headerLongPressDownX)
                                val dy = kotlin.math.abs(ev.rawY - headerLongPressDownY)
                                if (dx > touchSlop || dy > touchSlop) {
                                    cancelHeaderLongPress()
                                }
                            }
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            cancelHeaderLongPress()
                        }
                    }
                } else if (headerLongPressRunnable != null) {
                    cancelHeaderLongPress()
                }
            }
            if (args == null) method.invoke(orig) else method.invoke(orig, *args)
        } as Window.Callback
        win.callback = proxy
    }

    private fun restoreWindowCallback() {
        val orig = wrappedWindowCallback ?: return
        wrappedWindowCallback = null
        runCatching { activity.window?.callback = orig }
    }

    private fun readActiveEmailFromTngAccountPb(): String {
        val tngFile = java.io.File(activity.filesDir, "tng/shared/Account.pb")
        if (!tngFile.isFile || !tngFile.canRead()) return ""
        val mtime = tngFile.lastModified()
        val len = tngFile.length()
        if (mtime != cachedTngAccountMtime || len != cachedTngAccountLen) {
            val found = runCatching {
                val raw = String(tngFile.readBytes(), Charsets.ISO_8859_1)
                TNG_EMAIL_REGEX.find(raw)?.value?.trim()?.lowercase(java.util.Locale.US).orEmpty()
            }.getOrDefault("")
            cachedTngAccountMtime = mtime
            cachedTngAccountLen = len
            cachedTngAccountEmail = found
        }
        return cachedTngAccountEmail
    }

    private fun loadAccountDirectory(): RobinDexResolver.TikTokAccountDirectory {
        val pbFile = java.io.File(activity.filesDir, "AccountData.pb")
        if (pbFile.isFile && pbFile.canRead()) {
            val mtime = pbFile.lastModified()
            val len = pbFile.length()
            if (mtime != cachedAccountDataMtime || len != cachedAccountDataLen) {
                val parsed = runCatching {
                    RobinDexResolver.parseTikTokAccountDirectory(pbFile.readBytes())
                }.getOrDefault(RobinDexResolver.TikTokAccountDirectory())
                cachedAccountDataMtime = mtime
                cachedAccountDataLen = len
                cachedAccountDir = parsed
            }
        }
        return cachedAccountDir
    }

    private fun resolveActiveAccountKey(): String? {
        val tngEmail = readActiveEmailFromTngAccountPb()
        if (tngEmail.contains('@') && !tngEmail.contains(' ')) return tngEmail

        val directEmail = NativeRobinHooks.footerAccountEmail.trim().lowercase(java.util.Locale.US)
        if (directEmail.contains('@') && !directEmail.contains(' ')) return directEmail

        val dir = loadAccountDirectory()
        val acctId = detectActiveAccountId()
        if (!acctId.isNullOrEmpty()) {
            dir.emailById[acctId]?.takeIf { it.contains('@') }?.let { return it }
        }

        val displayName = NativeRobinHooks.footerAccountName.trim().lowercase(java.util.Locale.US)
        if (displayName.isNotEmpty()) {
            if (displayName.contains('@') && !displayName.contains(' ')) return displayName
            dir.emailByName[displayName]?.takeIf { it.contains('@') }?.let { return it }
        }

        return acctId?.let { "id:$it" }
    }

    private fun syncActiveAccount(notifyIfChanged: Boolean) {
        val accountKey = resolveActiveAccountKey() ?: return
        if (CompanionBridge.setActiveAccountKey(activity, accountKey)) {
            android.util.Log.i("GeminiCompanion", "Resolved active Gemini account key: $accountKey")
            if (notifyIfChanged) {
                NativeRobinHooks.onAccountChanged(activity, accountKey)
                mainHandler.post {
                    if (!destroyed && !activity.isFinishing) {
                        projectsOverlay.triggerSyncIfConfigured()
                    }
                }
            }
        }
    }

    companion object {
        private val TNG_EMAIL_REGEX = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
    }

    private fun detectActiveAccountId(): String? {
        fun extractFromBundle(bundle: Any?): String? {
            if (bundle !is android.os.Bundle) return null
            val raw = runCatching { @Suppress("DEPRECATION") bundle.get("TIKTOK_FRAGMENT_ACCOUNT_ID") }.getOrNull()
                ?: return null
            val s = raw.toString().trim()
            return s.takeIf { it.isNotEmpty() && it != "-1" && it != "0" }
        }

        fun scanFragmentManager(fm: Any?, depth: Int = 0): String? {
            if (fm == null || depth > 4) return null
            val frags = runCatching {
                fm.javaClass.getMethod("getFragments").invoke(fm) as? List<*>
            }.getOrNull().orEmpty()
            for (frag in frags.asReversed()) {
                if (frag == null) continue
                val args = runCatching { frag.javaClass.getMethod("getArguments").invoke(frag) }.getOrNull()
                extractFromBundle(args)?.let { return it }
                val childFm = runCatching { frag.javaClass.getMethod("getChildFragmentManager").invoke(frag) }.getOrNull()
                scanFragmentManager(childFm, depth + 1)?.let { return it }
            }
            return null
        }

        val sfm = runCatching { activity.javaClass.getMethod("getSupportFragmentManager").invoke(activity) }.getOrNull()
        scanFragmentManager(sfm)?.let { return it }
        return extractFromBundle(activity.intent?.extras)
    }
}
