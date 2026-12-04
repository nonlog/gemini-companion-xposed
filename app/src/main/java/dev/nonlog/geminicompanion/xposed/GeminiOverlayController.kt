package dev.nonlog.geminicompanion.xposed

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import dev.nonlog.geminicompanion.model.CompanionSettings
import dev.nonlog.geminicompanion.storage.CompanionBridge

class GeminiOverlayController(
    private val activity: Activity,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var settings: CompanionSettings = CompanionSettings()
    private val projectsOverlay = SidebarProjectsOverlay(activity, mainHandler) { updated ->
        settings = updated
        scheduleSync(delayMs = 50L)
    }
    private val quotaOverlay = QuotaCardOverlay(activity, mainHandler) { updated ->
        settings = updated
        scheduleSync(delayMs = 50L)
    }
    private val autoHighController = AutoHighController(activity, mainHandler)

    private var attached = false
    private var destroyed = false
    private var syncPending = false
    private var lastDrawerOpen: Boolean? = null
    private var activePreDrawDrawer: ViewGroup? = null

    private val preDrawListener = ViewTreeObserver.OnPreDrawListener {
        val d = activePreDrawDrawer
        if (!destroyed && d != null && lastDrawerOpen == true && settings.enabled && settings.replaceNotebooks) {
            projectsOverlay.syncScrollFrame(d, settings)
        }
        true
    }

    private val layoutListener = ViewTreeObserver.OnGlobalLayoutListener {
        scheduleSync(delayMs = 140L)
    }

    private val syncRunnable = Runnable {
        syncPending = false
        if (!destroyed && !activity.isFinishing) {
            performSync()
        }
    }

    fun attach() {
        if (attached) return
        attached = true
        settings = CompanionBridge.loadSettings(activity)
        quotaOverlay.loadInitial()
        activity.intent?.dataString?.let { data ->
            projectsOverlay.updateCurrentChatContext(convId = data, title = null)
        }
        runCatching {
            activity.window?.decorView?.viewTreeObserver?.addOnGlobalLayoutListener(layoutListener)
        }
        scheduleSync(delayMs = 300L)
    }

    fun onResume() {
        settings = CompanionBridge.loadSettings(activity)
        scheduleSync(delayMs = 200L)
    }

    fun detach() {
        destroyed = true
        mainHandler.removeCallbacks(syncRunnable)
        detachPreDrawListener()
        runCatching {
            activity.window?.decorView?.viewTreeObserver?.removeOnGlobalLayoutListener(layoutListener)
        }
        quotaOverlay.hide()
        projectsOverlay.hide()
    }

    private fun attachPreDrawListener(drawer: ViewGroup) {
        if (activePreDrawDrawer === drawer) return
        detachPreDrawListener()
        activePreDrawDrawer = drawer
        runCatching { drawer.viewTreeObserver?.addOnPreDrawListener(preDrawListener) }
    }

    private fun detachPreDrawListener() {
        val prev = activePreDrawDrawer ?: return
        activePreDrawDrawer = null
        runCatching { prev.viewTreeObserver?.removeOnPreDrawListener(preDrawListener) }
    }

    private fun scheduleSync(delayMs: Long) {
        if (destroyed || syncPending) return
        syncPending = true
        mainHandler.postDelayed(syncRunnable, delayMs)
    }

    private fun performSync() {
        val decor = activity.window?.decorView ?: return
        if (!settings.enabled) {
            quotaOverlay.hide()
            projectsOverlay.hide()
            return
        }

        val drawer = UiNodeInspector.findViewByResourceName(
            decor,
            "assistant_robin_side_nav_host_drawer_container",
        ) as? ViewGroup

        val drawerNodes = if (drawer != null && drawer.visibility == View.VISIBLE && drawer.childCount > 0) {
            UiNodeInspector.collectNodes(drawer, maxNodes = 260)
        } else {
            emptyList()
        }

        val drawerOpen = drawer != null && drawerNodes.any {
            it.contentDesc.equals("Close sidebar", ignoreCase = true) ||
                it.contentDesc.equals("Settings", ignoreCase = true) ||
                it.text.equals("New chat", ignoreCase = true) ||
                it.text.equals("Notebooks", ignoreCase = true)
        }

        if (lastDrawerOpen != drawerOpen) {
            lastDrawerOpen = drawerOpen
            android.util.Log.i(
                "GeminiCompanion",
                "Drawer state changed: open=$drawerOpen drawerFound=${drawer != null} nodes=${drawerNodes.size}",
            )
        }

        if (drawer != null && drawerOpen) {
            attachPreDrawListener(drawer)
            quotaOverlay.attachOrUpdate(drawer, drawerNodes, settings, drawerVisible = true)
            projectsOverlay.attachOrUpdate(drawer, drawerNodes, settings, drawerVisible = true)
        } else {
            detachPreDrawListener()
            quotaOverlay.hide()
            projectsOverlay.hide()

            val allNodes = UiNodeInspector.collectNodes(decor, maxNodes = 180)
            quotaOverlay.onNativeUsageNodesObserved(allNodes)
            autoHighController.maybeEnsureHigh(decor, settings, drawerVisible = false)
        }
    }
}
