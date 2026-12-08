package dev.nonlog.geminicompanion.xposed

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.util.Log
import dev.nonlog.geminicompanion.storage.CompanionBridge
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

class GeminiCompanionEntry : XposedModule() {
    companion object {
        private const val TAG = "GeminiCompanion"
        private const val GOOGLE_APP_PKG = "com.google.android.googlequicksearchbox"
        private const val ROBIN_MAIN_ACTIVITY =
            "com.google.android.apps.search.assistant.surfaces.voice.robin.main.MainActivity"

        private val HOOKS_INSTALLED = AtomicBoolean(false)
        private val LIFECYCLE_REGISTERED = AtomicBoolean(false)
        private val controllers = Collections.synchronizedMap(WeakHashMap<Activity, GeminiOverlayController>())
    }

    private var currentProcessName: String = ""

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        currentProcessName = param.processName
        runCatching {
            val m = this.javaClass.getMethod("getRemotePreferences", String::class.java)
            val remote = m.invoke(this, dev.nonlog.geminicompanion.storage.CompanionProvider.PREFS_NAME) as? android.content.SharedPreferences
            CompanionBridge.setRemotePreferences(remote)
        }
        log(Log.INFO, TAG, "Loaded Gemini Companion v0.10.0 (DexKit Auto-Adapt) in process=$currentProcessName api=$apiVersion")
    }

    override fun onPackageLoaded(param: XposedModuleInterface.PackageLoadedParam) {
        if (param.packageName != GOOGLE_APP_PKG) return
        installBootstrapHooks()
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (param.packageName != GOOGLE_APP_PKG) return
        installBootstrapHooks()
    }

    private fun installBootstrapHooks() {
        if (!RobinDexResolver.isRobinEligibleProcess(currentProcessName)) return
        if (!HOOKS_INSTALLED.compareAndSet(false, true)) return

        // 1. Hook Application.attach(Context) — runs before Application.onCreate(), Hilt init, and any Activity
        runCatching {
            val attachMethod = Application::class.java.getDeclaredMethod("attach", Context::class.java)
            hook(attachMethod)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val res = chain.proceed()
                    val app = chain.thisObject as? Application
                    if (app != null) {
                        NativeRobinHooks.appContext = app
                        app.classLoader?.let { NativeRobinHooks.install(this@GeminiCompanionEntry, it, currentProcessName) }
                        NativeRobinHooks.refreshCache(app)
                        registerActivityCallbacks(app, "Application.attach")
                    }
                    res
                }
            log(Log.INFO, TAG, "Hooked Application.attach in $currentProcessName")
        }.onFailure { t ->
            log(Log.ERROR, TAG, "Failed to hook Application.attach", t)
        }

        // 2. Direct Activity.onResume() hook as belt-and-suspenders guarantee for Robin MainActivity
        runCatching {
            val onResumeMethod = Activity::class.java.getDeclaredMethod("onResume")
            hook(onResumeMethod)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val res = chain.proceed()
                    val activity = chain.thisObject as? Activity
                    if (activity != null && activity.javaClass.name == ROBIN_MAIN_ACTIVITY) {
                        ensureControllerAttached(activity, "Activity.onResume")
                    }
                    res
                }
            log(Log.INFO, TAG, "Hooked Activity.onResume in $currentProcessName")
        }.onFailure { t ->
            log(Log.ERROR, TAG, "Failed to hook Activity.onResume", t)
        }
    }

    private fun heartbeatLabel(): String {
        val base = currentProcessName.ifBlank { GOOGLE_APP_PKG }
        val summary = NativeRobinHooks.activeHookSummary
        return if (summary.isNotBlank()) "$base · $summary" else base
    }

    private fun ensureControllerAttached(activity: Activity, source: String) {
        val appCtx = activity.applicationContext ?: activity
        NativeRobinHooks.appContext = appCtx
        activity.classLoader?.let { NativeRobinHooks.install(this, it, currentProcessName) }
        runCatching { CompanionBridge.recordHeartbeat(activity, heartbeatLabel()) }
        val existing = controllers[activity]
        if (existing != null) {
            existing.onResume()
            return
        }
        log(Log.INFO, TAG, "Attaching GeminiOverlayController to MainActivity via $source")
        val ctrl = GeminiOverlayController(activity)
        controllers[activity] = ctrl
        ctrl.attach()
    }

    private fun registerActivityCallbacks(app: Application, source: String) {
        if (!LIFECYCLE_REGISTERED.compareAndSet(false, true)) return
        log(Log.INFO, TAG, "Registering ActivityLifecycleCallbacks via $source ($currentProcessName)")
        runCatching { CompanionBridge.recordHeartbeat(app, heartbeatLabel()) }

        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (activity.javaClass.name == ROBIN_MAIN_ACTIVITY) {
                    ensureControllerAttached(activity, "Lifecycle.onActivityCreated")
                }
            }

            override fun onActivityResumed(activity: Activity) {
                if (activity.javaClass.name == ROBIN_MAIN_ACTIVITY) {
                    ensureControllerAttached(activity, "Lifecycle.onActivityResumed")
                }
            }

            override fun onActivityDestroyed(activity: Activity) {
                controllers.remove(activity)?.detach()
            }

            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        })
    }
}
