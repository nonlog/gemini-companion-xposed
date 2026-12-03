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
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

class GeminiCompanionEntry : XposedModule() {
    companion object {
        private const val TAG = "GeminiCompanion"
        private const val GOOGLE_APP_PKG = "com.google.android.googlequicksearchbox"
        private const val ROBIN_MAIN_ACTIVITY =
            "com.google.android.apps.search.assistant.surfaces.voice.robin.main.MainActivity"

        private val HOOKED = AtomicBoolean(false)
        private val LIFECYCLE_REGISTERED = AtomicBoolean(false)
        private val controllers = WeakHashMap<Activity, GeminiOverlayController>()
    }

    private var currentProcessName: String = ""

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        currentProcessName = param.processName
        log(Log.INFO, TAG, "Loaded Gemini Companion in process=$currentProcessName api=$apiVersion")
    }

    override fun onPackageLoaded(param: XposedModuleInterface.PackageLoadedParam) {
        if (param.packageName != GOOGLE_APP_PKG) return
        installApplicationHook()
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (param.packageName != GOOGLE_APP_PKG) return
        installApplicationHook()
    }

    private fun installApplicationHook() {
        if (!HOOKED.compareAndSet(false, true)) return
        try {
            val onCreateMethod = Application::class.java.getDeclaredMethod("onCreate")
            hook(onCreateMethod)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val res = chain.proceed()
                    val app = chain.thisObject as? Application
                    if (app != null) {
                        registerActivityCallbacks(app)
                    }
                    res
                }
            log(Log.INFO, TAG, "Hooked Application.onCreate for $GOOGLE_APP_PKG ($currentProcessName)")
        } catch (t: Throwable) {
            HOOKED.set(false)
            log(Log.ERROR, TAG, "Failed to hook Application.onCreate", t)
        }
    }

    private fun registerActivityCallbacks(app: Application) {
        if (!LIFECYCLE_REGISTERED.compareAndSet(false, true)) return
        runCatching { CompanionBridge.recordHeartbeat(app, currentProcessName.ifBlank { GOOGLE_APP_PKG }) }

        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (activity.javaClass.name == ROBIN_MAIN_ACTIVITY) {
                    runCatching { CompanionBridge.recordHeartbeat(activity, currentProcessName) }
                    val ctrl = GeminiOverlayController(activity)
                    controllers[activity] = ctrl
                    ctrl.attach()
                }
            }

            override fun onActivityResumed(activity: Activity) {
                controllers[activity]?.onResume()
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
