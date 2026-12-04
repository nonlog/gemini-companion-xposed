package dev.nonlog.geminicompanion.xposed

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import dev.nonlog.geminicompanion.model.CompanionSettings
import dev.nonlog.geminicompanion.model.ProjectIconCatalog
import dev.nonlog.geminicompanion.model.ProjectStoreState
import dev.nonlog.geminicompanion.model.QuotaSnapshot
import dev.nonlog.geminicompanion.model.QuotaWindow
import dev.nonlog.geminicompanion.storage.CompanionBridge
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Native Jetpack Compose & ViewModel hooks for Google App (Robin / Gemini Android 17.80+):
 * 1. Injects native Compose `ckup("projects")` + `ckuo(NEW_SUPERPROJECT)` + `ckuv` folders +
 *    `ckuw` expanded chats directly into Gemini's SideNav `LazyColumn` (`ckwy.g` / `ckuy.b`).
 * 2. Injects native Compose "Move to project" / "Remove from project" (`ckph` / `ckpg.d` / `ckpg.e`)
 *    into SideNav V3 conversation menus (`ckvl` + `ckvk`), plus legacy `ckpp` sheets.
 * 3. Silently switches manual Chat models to High thinking level via `ModeSelectorViewModel` (`bdnp` + `bcyp`).
 * 4. Captures exact float quota & reset timestamps directly from `UsageLimitsViewModel` (`clfq` / `clgg` / `clgc`).
 */
object NativeRobinHooks {
    private const val TAG = "GeminiCompanion"
    private const val MOVE_TO_PROJECT_BTN_ID = 2131430500
    private const val REMOVE_FROM_PROJECT_BTN_ID = 2131430495
    private const val PROJECTS_TITLE_RES_ID = 2132088725
    private const val MOVE_TO_PROJECT_TEXT_RES_ID = 2132083510
    private const val MOVE_TO_PROJECT_ICON_RES_ID = 2131231574
    private const val REMOVE_FROM_PROJECT_TEXT_RES_ID = 2132083513
    private const val REMOVE_FROM_PROJECT_ICON_RES_ID = 2131232566
    private const val USAGE_LIMITS_VM_CLASS =
        "com.google.android.apps.search.assistant.surfaces.voice.robin.ui.usagelimits.UsageLimitsViewModel"

    data class KnownThread(
        val normConvId: String,
        val rawThreadId: String,
        val title: String,
        val gtgl: Any,
        val isSelected: Boolean,
    )

    private data class SyntheticChatTarget(
        val projectId: String,
        val normConvId: String,
        val title: String,
        val matchedGtgl: Any?,
    )

    private val sideNavInstalled = AtomicBoolean(false)
    private val composeMenuInstalled = AtomicBoolean(false)
    private val threadSheetInstalled = AtomicBoolean(false)
    private val autoHighInstalled = AtomicBoolean(false)
    private val quotaInstalled = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var xposedRef: XposedModule? = null

    @Volatile
    var appContext: Context? = null

    @Volatile
    var isSideNavHookActive: Boolean = false
        private set

    @Volatile
    var isAutoHighHookActive: Boolean = false
        private set

    @Volatile
    var footerAccountName: String = ""
        private set

    @Volatile
    var footerTierLabel: String = ""
        private set

    @Volatile
    var activeConvId: String = ""
        private set

    @Volatile
    var activeChatTitle: String = ""
        private set

    @Volatile
    private var observedThreadIdPrefix: String = "c_"

    val knownThreadsByConvId = ConcurrentHashMap<String, KnownThread>()
    val knownThreadsByTitle = ConcurrentHashMap<String, KnownThread>()
    private val syntheticChatTargets = ConcurrentHashMap<String, SyntheticChatTarget>()
    private val customProjectDrawableById = ConcurrentHashMap<String, Int>()
    private val composePainterIconCache = ConcurrentHashMap<Int, Any>()
    @Volatile
    private var isComposePainterIconHookActive: Boolean = false
    @Volatile
    private var lastMoveSheetRequestMs: Long = 0L
    private val autoHighSwitchedScopes: MutableSet<String> = Collections.synchronizedSet(HashSet())
    private val originalCkuyMap: MutableMap<Any, Any> = Collections.synchronizedMap(WeakHashMap())
    private val usageLimitsVmByActivity: MutableMap<Activity, Any> = Collections.synchronizedMap(WeakHashMap())

    @Volatile
    private var latestUsageLimitsProvider: Any? = null

    @Volatile
    private var cachedProviderOwner: Any? = null

    @Volatile
    private var cachedProviderVm: Any? = null

    @Volatile
    private var lastQuotaRefreshAtMs: Long = 0L

    @Volatile
    private var latestQuickLinkHandler: Any? = null

    @Volatile
    private var latestQuickLinkInvoke: Method? = null

    @Volatile
    private var latestNewChatCkuo: Any? = null

    /**
     * Triggers Gemini Android's native SideNav "New chat" QuickLink (`ckvg.a(ckuo)`),
     * closing the drawer cleanly and starting a brand-new conversation regardless of scroll position.
     */
    fun triggerNativeNewChat(): Boolean {
        val handler = latestQuickLinkHandler ?: return false
        val invokeMethod = latestQuickLinkInvoke ?: return false
        val ckuo = latestNewChatCkuo ?: return false
        return runCatching {
            invokeMethod.invoke(handler, ckuo)
            xlog(Log.INFO, "Triggered native SideNav NEW_CHAT QuickLink")
            true
        }.onFailure { t ->
            xlog(Log.WARN, "triggerNativeNewChat failed: ${t.message}")
        }.getOrDefault(false)
    }

    private fun tryCreateViewModelFromOwner(owner: Any, vmClass: Class<*>): Any? {
        return runCatching {
            val factory = owner.javaClass.getMethod("getDefaultViewModelProviderFactory").invoke(owner)
                ?: return null
            val extras = runCatching {
                owner.javaClass.getMethod("getDefaultViewModelCreationExtras").invoke(owner)
            }.getOrNull()
            val vmBase = vmClass.superclass
            if (extras != null) {
                val create2 = factory.javaClass.methods.firstOrNull { m ->
                    m.parameterCount == 2 &&
                        m.parameterTypes[0] == Class::class.java &&
                        m.parameterTypes[1].isInstance(extras) &&
                        (vmBase == null || vmBase.isAssignableFrom(m.returnType) || m.returnType == Any::class.java)
                }
                if (create2 != null) {
                    runCatching { create2.invoke(factory, vmClass, extras) }.getOrNull()?.let { return it }
                }
            }
            val create1 = factory.javaClass.methods.firstOrNull { m ->
                m.parameterCount == 1 &&
                    m.parameterTypes[0] == Class::class.java &&
                    (vmBase == null || vmBase.isAssignableFrom(m.returnType) || m.returnType == Any::class.java)
            }
            create1?.invoke(factory, vmClass)
        }.getOrNull()
    }

    private fun collectFragmentsRecursively(fm: Any, out: MutableList<Any>, depth: Int = 0) {
        if (depth > 5) return
        val frags = runCatching {
            fm.javaClass.getMethod("getFragments").invoke(fm) as? List<*>
        }.getOrNull() ?: return
        for (f in frags.filterNotNull()) {
            out.add(f)
            val childFm = runCatching {
                f.javaClass.getMethod("getChildFragmentManager").invoke(f)
            }.getOrNull()
            if (childFm != null) {
                collectFragmentsRecursively(childFm, out, depth + 1)
            }
        }
    }

    /**
     * Fetches live 5h/7d quota directly via Gemini's Hilt-injected UsageLimitsViewModel.c(Context)
     * in the background without ever opening Settings → Usage limits:
     * 1. Primary path: invokes Hilt's `xty.aT()` `Provider<UsageLimitsViewModel>` (`hsfw.hX()`)
     *    captured automatically on Robin cold start.
     * 2. Fallback path: walks active Robin Hilt Fragments' `getDefaultViewModelProviderFactory()`.
     * The resulting `clfq` emission is automatically captured by [installQuotaHooks].
     */
    fun triggerBackgroundQuotaRefresh(activity: Activity? = null, force: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        if (!force && now - lastQuotaRefreshAtMs < 45_000L) return true
        val ctx = activity ?: appContext ?: return false
        val cl = ctx.classLoader ?: return false
        lastQuotaRefreshAtMs = now

        return runCatching {
            val vmClass = Class.forName(USAGE_LIMITS_VM_CLASS, false, cl)

            val vm: Any = run {
                // 1. Prefer creating a dedicated ViewModel via the active Robin Hilt Fragment's factory
                //    so its Hilt ViewModelLifecycle / CoroutineScope (`hwht`) stays alive permanently.
                val fromActivity = if (activity != null) {
                    usageLimitsVmByActivity[activity] ?: run {
                        val candidates = ArrayList<Any>()
                        runCatching {
                            val sfm = activity.javaClass.getMethod("getSupportFragmentManager").invoke(activity)
                            if (sfm != null) collectFragmentsRecursively(sfm, candidates)
                        }
                        candidates.add(activity)
                        val created = candidates.asReversed().firstNotNullOfOrNull { owner ->
                            tryCreateViewModelFromOwner(owner, vmClass)
                        }
                        if (created != null) {
                            usageLimitsVmByActivity[activity] = created
                        }
                        created
                    }
                } else {
                    null
                }

                if (fromActivity != null) {
                    fromActivity
                } else {
                    // 2. Fallback / cold-start path: invoke latest active Hilt `xty.aT()` Provider (`hsfw.hX()`)
                    val provider = latestUsageLimitsProvider
                        ?: error("No Hilt Fragment or UsageLimitsViewModel provider ready yet")
                    val existing = if (cachedProviderOwner === provider) cachedProviderVm else null
                    if (existing != null) {
                        existing
                    } else {
                        val getMethod = runCatching { provider.javaClass.getMethod("hX") }.getOrNull()
                            ?: provider.javaClass.methods.firstOrNull { m ->
                                m.parameterCount == 0 && m.returnType == Any::class.java && m.name != "toString" && m.name != "clone"
                            }
                            ?: error("No provider getter on ${provider.javaClass.name}")
                        val created = getMethod.invoke(provider)
                            ?: error("Hilt provider returned null UsageLimitsViewModel")
                        cachedProviderOwner = provider
                        cachedProviderVm = created
                        created
                    }
                }
            }

            val fetchMethod = vmClass.getMethod("c", Context::class.java)
            fetchMethod.invoke(vm, ctx)
            xlog(Log.INFO, "Triggered background UsageLimitsViewModel.c() refresh (force=$force, viaProvider=${latestUsageLimitsProvider != null})")
            true
        }.onFailure { t ->
            val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
            xlog(Log.WARN, "Background quota refresh deferred: ${cause.javaClass.simpleName}: ${cause.message}")
            lastQuotaRefreshAtMs = 0L
        }.getOrDefault(false)
    }

    // Callbacks wired to the active Robin MainActivity controller
    @Volatile
    var onNewProjectClicked: (() -> Unit)? = null

    @Volatile
    var onProjectFolderClicked: ((projectId: String) -> Unit)? = null

    @Volatile
    var onProjectFolderLongClicked: ((projectId: String) -> Unit)? = null

    @Volatile
    var onMoveThreadRequested: ((rawThreadId: String, title: String) -> Unit)? = null

    @Volatile
    var onRemoveThreadFromProject: ((rawThreadId: String, title: String) -> Unit)? = null

    @Volatile
    private var latestSheetRawId: String = ""

    @Volatile
    private var latestSheetCleanTitle: String = ""

    @Volatile
    var onUnindexedChatClicked: ((title: String) -> Unit)? = null

    @Volatile
    var onQuotaCaptured: ((QuotaSnapshot) -> Unit)? = null

    @Volatile
    var onIsTaskModeActive: (() -> Boolean)? = null

    // Cached settings & projects for zero-jank Compose frame reads
    @Volatile
    private var cachedSettings: CompanionSettings? = null

    @Volatile
    private var cachedProjects: ProjectStoreState? = null

    @Volatile
    private var lastCacheLoadMs: Long = 0L

    // Host-ClassLoader Compose MutableState<Int> subscribed inside ckwy.g
    @Volatile
    private var composeRevisionState: Any? = null

    @Volatile
    private var stateGetMethod: Method? = null

    @Volatile
    private var stateSetMethod: Method? = null

    private var revisionCounter: Int = 1

    private fun xlog(priority: Int, msg: String, tr: Throwable? = null) {
        val m = xposedRef
        if (m != null) {
            if (tr != null) m.log(priority, TAG, msg, tr) else m.log(priority, TAG, msg)
        }
        when {
            priority >= Log.ERROR -> if (tr != null) Log.e(TAG, msg, tr) else Log.e(TAG, msg)
            priority == Log.WARN -> if (tr != null) Log.w(TAG, msg, tr) else Log.w(TAG, msg)
            else -> Log.i(TAG, msg)
        }
    }

    fun refreshCache(context: Context? = appContext) {
        val ctx = context ?: return
        cachedSettings = CompanionBridge.loadSettings(ctx)
        cachedProjects = CompanionBridge.loadProjects(ctx)
        lastCacheLoadMs = System.currentTimeMillis()
    }

    fun notifyStateChanged(context: Context? = appContext) {
        refreshCache(context)
        mainHandler.post {
            runCatching {
                val st = composeRevisionState
                val setter = stateSetMethod
                if (st != null && setter != null) {
                    revisionCounter += 1
                    setter.invoke(st, Integer.valueOf(revisionCounter))
                }
            }.onFailure { t ->
                xlog(Log.WARN, "notifyStateChanged failed: ${t.message}")
            }
        }
    }

    private fun ensureFreshCache(): Pair<CompanionSettings, ProjectStoreState>? {
        val ctx = appContext ?: return null
        val now = System.currentTimeMillis()
        var s = cachedSettings
        var p = cachedProjects
        if (s == null || p == null || now - lastCacheLoadMs > 2500L) {
            s = CompanionBridge.loadSettings(ctx)
            p = CompanionBridge.loadProjects(ctx)
            cachedSettings = s
            cachedProjects = p
            lastCacheLoadMs = now
        }
        return s to p
    }

    fun getRecentThreadsList(): List<KnownThread> {
        val byTitle = LinkedHashMap<String, KnownThread>()
        for (kt in knownThreadsByConvId.values) {
            if (kt.title.isNotBlank()) {
                byTitle.putIfAbsent(kt.title.lowercase(Locale.US), kt)
            }
        }
        return byTitle.values.toList()
    }

    fun install(module: XposedModule, classLoader: ClassLoader) {
        xposedRef = module
        if (!sideNavInstalled.get()) installSideNavHooks(module, classLoader)
        if (!composeMenuInstalled.get()) installComposeThreadMenuHooks(module, classLoader)
        if (!threadSheetInstalled.get()) installThreadSheetHooks(module, classLoader)
        if (!autoHighInstalled.get()) installAutoHighHooks(module, classLoader)
        if (!quotaInstalled.get()) installQuotaHooks(module, classLoader)
    }

    private fun installSideNavHooks(module: XposedModule, cl: ClassLoader) {
        runCatching {
            val ckwyClass = Class.forName("clpm", false, cl)
            val ckvqClass = Class.forName("cloc", false, cl)
            val ckuyClass = Class.forName("clnj", false, cl)
            val ckupClass = Class.forName("clna", false, cl)
            val ckuoClass = Class.forName("clmz", false, cl)
            val ckunClass = Class.forName("clmy", false, cl)
            val ckuvClass = Class.forName("clng", false, cl)
            val ckuwClass = Class.forName("clnh", false, cl)
            val ckutClass = Class.forName("clne", false, cl)
            val ckurClass = Class.forName("clnc", false, cl)
            val gtakClass = Class.forName("guxr", false, cl)
            val gtglClass = Class.forName("gvdr", false, cl)
            val hvudClass = Class.forName("hxsm", false, cl)
            val hvudUnit = hvudClass.getDeclaredField("a").apply { isAccessible = true }.get(null)

            // Compose MutableState in Google App's ClassLoader for instant recomposition
            runCatching {
                val hviClass = Class.forName("hvn", false, cl)
                val hwbClass = Class.forName("hwg", false, cl)
                val structuralPolicy = hwbClass.getDeclaredField("a").apply { isAccessible = true }.get(null)
                val ctor = hviClass.declaredConstructors.first { it.parameterCount == 2 }.apply { isAccessible = true }
                val stateObj = ctor.newInstance(Integer.valueOf(0), structuralPolicy)
                val getter = hviClass.getMethod("dE").apply { isAccessible = true }
                val setter = hviClass.getMethod("j", Any::class.java).apply { isAccessible = true }
                composeRevisionState = stateObj
                stateGetMethod = getter
                stateSetMethod = setter
                xlog(Log.INFO, "Initialized Compose MutableState recomposition bridge")
            }.onFailure { t ->
                xlog(Log.WARN, "Compose MutableState bridge unavailable: ${t.javaClass.simpleName}: ${t.message}")
            }

            val ckvqFieldA = ckvqClass.getDeclaredField("a").apply { isAccessible = true }
            val ckvqCtor = ckvqClass.declaredConstructors.first { it.parameterCount == 36 }.apply { isAccessible = true }
            val ckvqParamFieldNames = arrayOf(
                "a", "b", "c", "d", "e", "f", "g", "h", "i", "j",
                "k", "l", "m", "n", "o", "p", "q", "r", "s", "t",
                "u", "v", "w", "x", "z", "A", "B", "C", "D", "E",
                "F", "G", "H", "I", "K", "J",
            )
            val ckvqOrderedFields: Array<Field> = ckvqParamFieldNames.map { name ->
                ckvqClass.getDeclaredField(name).apply { isAccessible = true }
            }.toTypedArray()

            val ckuyParamFieldNames = arrayOf("a", "b", "c", "d", "e", "f", "g", "h", "i", "j", "k", "l", "m", "n", "o", "p")
            val ckuyOrderedFields: Array<Field> = ckuyParamFieldNames.map { name ->
                ckuyClass.getDeclaredField(name).apply { isAccessible = true }
            }.toTypedArray()
            val ckuyCtor = ckuyClass.declaredConstructors.first { it.parameterCount == 16 }.apply { isAccessible = true }

            val ckupFieldA = ckupClass.getDeclaredField("a").apply { isAccessible = true }
            val ckupFieldB = ckupClass.getDeclaredField("b").apply { isAccessible = true }
            val ckupFieldD = ckupClass.getDeclaredField("d").apply { isAccessible = true }
            val ckupCtor7 = ckupClass.declaredConstructors.first { it.parameterCount == 7 }.apply { isAccessible = true }

            // clmy.q = NEW_SUPERPROJECT ("+ New project")
            val newProjectEnum = ckunClass.getDeclaredField("q").apply { isAccessible = true }.get(null)
            val ckuoCtor12 = ckuoClass.declaredConstructors.first {
                it.parameterCount == 12 && it.parameterTypes[0] == ckunClass && it.parameterTypes[7] != String::class.java
            }.apply { isAccessible = true }
            val ckuoFieldA = ckuoClass.getDeclaredField("a").apply { isAccessible = true }
            val ckvgClassRef = runCatching { Class.forName("clnp", false, cl) }.getOrNull()
            val ckvgInvokeRef = ckvgClassRef?.declaredMethods?.firstOrNull {
                it.name == "a" && it.parameterCount == 1
            }?.apply { isAccessible = true }
            if (ckvgInvokeRef != null) {
                latestQuickLinkInvoke = ckvgInvokeRef
            }

            val ckuvCtor = ckuvClass.declaredConstructors.first { it.parameterCount == 4 }.apply { isAccessible = true }
            val ckuvFieldB = ckuvClass.getDeclaredField("b").apply { isAccessible = true }

            val ckuwCtor = ckuwClass.declaredConstructors.first { it.parameterCount == 6 }.apply { isAccessible = true }
            val ckuwFieldA = ckuwClass.getDeclaredField("a").apply { isAccessible = true }
            val ckuwFieldB = ckuwClass.getDeclaredField("b").apply { isAccessible = true }

            val ckurFieldA = ckurClass.getDeclaredField("a").apply { isAccessible = true }
            val ckurFieldC = ckurClass.getDeclaredField("c").apply { isAccessible = true }

            fun obtainSpacer(existingBody: List<Any?>): Any? {
                existingBody.firstOrNull { it != null && it.javaClass == ckutClass }?.let { return it }
                return runCatching {
                    val c1 = ckutClass.declaredConstructors.firstOrNull {
                        it.parameterCount == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType
                    }?.apply { isAccessible = true }
                    if (c1 != null) {
                        c1.newInstance(1)
                    } else {
                        ckutClass.declaredConstructors.firstOrNull { it.parameterCount == 0 }
                            ?.apply { isAccessible = true }
                            ?.newInstance()
                    }
                }.getOrNull()
            }

            // Protobuf builders for gtak and gtgl
            val gtakDefault = gtakClass.getDeclaredField("a").apply { isAccessible = true }.get(null)
            val gtakCreateBuilder = gtakClass.getMethod("createBuilder")
            val gtakFieldB = runCatching { gtakClass.getDeclaredField("b").apply { isAccessible = true } }.getOrNull()
            val gtakFieldC = gtakClass.getDeclaredField("c").apply { isAccessible = true }
            val gtakFieldD = gtakClass.getDeclaredField("d").apply { isAccessible = true }
            val gtakFieldJ = runCatching { gtakClass.getDeclaredField("j").apply { isAccessible = true } }.getOrNull()
            val gtakFieldL = runCatching { gtakClass.getDeclaredField("l").apply { isAccessible = true } }.getOrNull()

            val gtglDefault = gtglClass.getDeclaredField("a").apply { isAccessible = true }.get(null)
            val gtglCreateBuilder = gtglClass.getMethod("createBuilder")
            val gtglToBuilder = gtglClass.getMethod("toBuilder")
            val gtglFieldB = runCatching { gtglClass.getDeclaredField("b").apply { isAccessible = true } }.getOrNull()
            val gtglFieldE = gtglClass.getDeclaredField("e").apply { isAccessible = true }
            val gtglFieldF = gtglClass.getDeclaredField("f").apply { isAccessible = true }

            fun buildGtak(id: String, displayTitle: String, iconId: Int): Any {
                val builder = gtakCreateBuilder.invoke(gtakDefault)!!
                val builderClass = builder.javaClass
                builderClass.getMethod("copyOnWrite").invoke(builder)
                val instField = generateSequence<Class<*>>(builderClass) { it.superclass }
                    .mapNotNull { runCatching { it.getDeclaredField("instance") }.getOrNull() }
                    .first()
                instField.isAccessible = true
                val inst = instField.get(builder)
                gtakFieldC.set(inst, id)
                gtakFieldD.set(inst, displayTitle)
                gtakFieldJ?.setBoolean(inst, false)
                gtakFieldL?.setInt(inst, iconId)
                gtakFieldB?.setInt(inst, gtakFieldB.getInt(inst) or 0xFFF)
                return builderClass.getMethod("build").invoke(builder)!!
            }

            fun buildGtgl(baseGtgl: Any?, threadId: String, title: String): Any {
                val builder = if (baseGtgl != null) {
                    gtglToBuilder.invoke(baseGtgl)!!
                } else {
                    gtglCreateBuilder.invoke(gtglDefault)!!
                }
                val builderClass = builder.javaClass
                builderClass.getMethod("copyOnWrite").invoke(builder)
                val instField = generateSequence<Class<*>>(builderClass) { it.superclass }
                    .mapNotNull { runCatching { it.getDeclaredField("instance") }.getOrNull() }
                    .first()
                instField.isAccessible = true
                val inst = instField.get(builder)
                gtglFieldE.set(inst, threadId)
                gtglFieldF.set(inst, title)
                gtglFieldB?.setInt(inst, gtglFieldB.getInt(inst) or 0x7)
                return builderClass.getMethod("build").invoke(builder)!!
            }

            // 1. Hook clpm.f(cloc, hpd, int)
            val gMethod = ckwyClass.declaredMethods.first {
                it.parameterCount == 3 && it.parameterTypes[0] == ckvqClass
            }.apply { isAccessible = true }

            module.hook(gMethod)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    runCatching {
                        val st = composeRevisionState
                        val g = stateGetMethod
                        if (st != null && g != null) g.invoke(st)
                    }

                    val origCkvq = chain.getArg(0) ?: return@intercept chain.proceed()
                    val inCkuy = ckvqFieldA.get(origCkvq) ?: return@intercept chain.proceed()
                    val origCkuy = originalCkuyMap[inCkuy] ?: inCkuy

                    runCatching {
                        if (ckvgClassRef != null) {
                            for (f in ckvqOrderedFields) {
                                val v = f.get(origCkvq)
                                if (v != null && ckvgClassRef.isInstance(v)) {
                                    latestQuickLinkHandler = v
                                    break
                                }
                            }
                        }

                        @Suppress("UNCHECKED_CAST")
                        val topLinks = ckuyOrderedFields[0].get(origCkuy) as? List<Any?> ?: emptyList()
                        @Suppress("UNCHECKED_CAST")
                        val bodyList = ckuyOrderedFields[1].get(origCkuy) as? List<Any?> ?: emptyList()

                        val allLinks = topLinks + bodyList
                        val foundNewChat = allLinks.firstOrNull { item ->
                            if (item == null || item.javaClass != ckuoClass) return@firstOrNull false
                            val eName = ((ckuoFieldA.get(item) as? Enum<*>)?.name ?: "").uppercase(Locale.US)
                            eName == "NEW_CHAT" || (eName.contains("NEW") && eName.contains("CHAT"))
                        } ?: runCatching {
                            val newChatEnum = ckunClass.enumConstants?.firstOrNull { c ->
                                val n = (c as? Enum<*>)?.name?.uppercase(Locale.US).orEmpty()
                                n == "NEW_CHAT" || (n.contains("NEW") && n.contains("CHAT"))
                            }
                            if (newChatEnum != null) {
                                ckuoCtor12.newInstance(
                                    newChatEnum,
                                    false, true, false, false, false, false,
                                    null, null, null, null, 1,
                                )
                            } else {
                                null
                            }
                        }.getOrNull()
                        if (foundNewChat != null) {
                            latestNewChatCkuo = foundNewChat
                        }

                        @Suppress("UNCHECKED_CAST")
                        val footerList = ckuyOrderedFields[2].get(origCkuy) as? List<Any?>
                        footerList?.firstOrNull { it != null && it.javaClass == ckurClass }?.let { ckur ->
                            footerTierLabel = (ckurFieldA.get(ckur) as? String).orEmpty().trim()
                            footerAccountName = (ckurFieldC.get(ckur) as? String).orEmpty().trim()
                        }

                        val recentsHeader = bodyList.firstOrNull {
                            it != null && it.javaClass == ckupClass && ckupFieldA.get(it) == "recents"
                        }
                        if (recentsHeader != null) {
                            @Suppress("UNCHECKED_CAST")
                            val recChildren = ckupFieldD.get(recentsHeader) as? List<Any?> ?: emptyList()
                            for (child in recChildren) {
                                if (child != null && child.javaClass == ckuwClass) {
                                    val gtgl = ckuwFieldB.get(child) ?: continue
                                    val rawE = (gtglFieldE.get(gtgl) as? String)?.trim().orEmpty()
                                    val title = (gtglFieldF.get(gtgl) as? String)?.trim().orEmpty()
                                    if (rawE.isEmpty() || rawE.startsWith("gxu_item::")) continue
                                    if (rawE.startsWith("c_")) observedThreadIdPrefix = "c_"
                                    else if (!rawE.contains(":")) observedThreadIdPrefix = ""
                                    val normId = ProjectStoreState.normalizeConvId(rawE)
                                    val selected = ckuwFieldA.getBoolean(child)
                                    val kt = KnownThread(normId, rawE, title, gtgl, selected)
                                    if (normId.isNotEmpty()) knownThreadsByConvId[normId] = kt
                                    if (title.isNotEmpty()) knownThreadsByTitle[title.lowercase(Locale.US)] = kt
                                    if (selected) {
                                        activeConvId = normId
                                        activeChatTitle = title
                                    }
                                }
                            }
                        }

                        val pair = ensureFreshCache() ?: return@runCatching
                        val (settings, projState) = pair
                        if (!settings.enabled || !settings.projectsEnabled) {
                            if (inCkuy !== origCkuy) {
                                val restoredArgs = Array(ckvqOrderedFields.size) { i ->
                                    if (i == 0) origCkuy else ckvqOrderedFields[i].get(origCkvq)
                                }
                                return@intercept chain.proceed(arrayOf(ckvqCtor.newInstance(*restoredArgs), chain.getArg(1), chain.getArg(2)))
                            }
                            return@runCatching
                        }

                        val projectChildren = ArrayList<Any>()
                        val newProjQuickLink = ckuoCtor12.newInstance(
                            newProjectEnum,
                            false, // isSelected
                            true,  // isEnabled
                            false, // hasUnread
                            false, // shouldShowNotebooksSplash
                            false, // showNewBadge
                            false, // showSoftBadge
                            null,  // badgeElementId
                            null,  // label
                            null,  // titleOverride
                            null,  // upsellData
                            1,     // INLINE
                        )
                        projectChildren.add(newProjQuickLink)

                        for (proj in projState.projects) {
                            val label = if (proj.items.isNotEmpty()) {
                                "${proj.name}  ·  ${proj.items.size}"
                            } else {
                                proj.name
                            }
                            val isProjActive = activeConvId.isNotEmpty() && proj.items.any {
                                ProjectStoreState.normalizeConvId(it.convId) == activeConvId
                            }
                            val gtakId = "gxu_proj_${proj.id}"
                            val iconSpec = ProjectIconCatalog.specFor(proj.icon, proj.iconId)
                            if (isComposePainterIconHookActive) {
                                customProjectDrawableById[gtakId] = iconSpec.syntheticResId
                            } else {
                                appContext?.let { hCtx ->
                                    val fallbackId = ProjectIconCatalog.resolveFallbackHostFolderId(hCtx)
                                    if (fallbackId != 0) customProjectDrawableById[gtakId] = fallbackId
                                }
                            }
                            val gtak = buildGtak(gtakId, label, proj.iconId.coerceIn(1, 19))
                            val folderItem = ckuvCtor.newInstance(isProjActive, gtak, 7, false)
                            projectChildren.add(folderItem)

                            if (!proj.collapsed) {
                                for (chat in proj.items) {
                                    val normCid = ProjectStoreState.normalizeConvId(chat.convId)
                                    val matched = knownThreadsByConvId[normCid]
                                        ?: knownThreadsByTitle[chat.title.trim().lowercase(Locale.US)]
                                    val synId = "gxu_item::${proj.id}::${chat.convId}"
                                    syntheticChatTargets[synId] = SyntheticChatTarget(
                                        projectId = proj.id,
                                        normConvId = normCid,
                                        title = chat.title,
                                        matchedGtgl = matched?.gtgl,
                                    )
                                    val synGtgl = buildGtgl(null, synId, "\u00A0\u00A0\u00A0\u00A0\u00A0\u00A0${chat.title}")
                                    val isChatSelected = matched?.isSelected == true ||
                                        (normCid.isNotEmpty() && normCid == activeConvId)
                                    projectChildren.add(
                                        ckuwCtor.newInstance(isChatSelected, synGtgl, false, 7, false, false)
                                    )
                                }
                            }
                        }

                        val ctx = appContext
                        val namedProjectsResId = ctx?.resources?.getIdentifier(
                            "assistant_robin_side_nav_projects_title",
                            "string",
                            ctx.packageName,
                        )?.takeIf { it != 0 }
                            ?: ctx?.resources?.getIdentifier(
                                "assistant_robin_side_nav_superprojects_title",
                                "string",
                                ctx.packageName,
                            )?.takeIf { it != 0 }
                        val titleResId = namedProjectsResId
                            ?: if (ctx != null && runCatching { ctx.getString(PROJECTS_TITLE_RES_ID).equals("Projects", ignoreCase = true) }.getOrDefault(false)) {
                                PROJECTS_TITLE_RES_ID
                            } else {
                                bodyList.firstOrNull { it != null && it.javaClass == ckupClass && ckupFieldA.get(it) == "notebooks" }
                                    ?.let { ckupFieldB.getInt(it) } ?: PROJECTS_TITLE_RES_ID
                            }

                        val projectsHeader = ckupCtor7.newInstance(
                            "projects",
                            titleResId,
                            projState.sectionCollapsed,
                            projectChildren,
                            null,
                            emptyList<Any>(),
                            false,
                        )

                        val spacer = obtainSpacer(bodyList)
                        val newBody = ArrayList<Any?>()
                        var inserted = false
                        val nbIdx = bodyList.indexOfFirst {
                            it != null && it.javaClass == ckupClass && ckupFieldA.get(it) == "notebooks"
                        }

                        if (nbIdx >= 0) {
                            for (idx in bodyList.indices) {
                                val item = bodyList[idx]
                                if (item != null && item.javaClass == ckupClass && ckupFieldA.get(item) == "projects") {
                                    continue
                                }
                                if (idx == nbIdx) {
                                    if (settings.replaceNotebooks) {
                                        newBody.add(projectsHeader)
                                    } else {
                                        newBody.add(item)
                                        if (spacer != null) newBody.add(spacer)
                                        newBody.add(projectsHeader)
                                    }
                                    inserted = true
                                } else {
                                    newBody.add(item)
                                }
                            }
                        } else {
                            val recIdx = bodyList.indexOfFirst {
                                it != null && it.javaClass == ckupClass && ckupFieldA.get(it) == "recents"
                            }
                            for (idx in bodyList.indices) {
                                val item = bodyList[idx]
                                if (item != null && item.javaClass == ckupClass && ckupFieldA.get(item) == "projects") {
                                    continue
                                }
                                if (!inserted && idx == recIdx) {
                                    newBody.add(projectsHeader)
                                    if (spacer != null) newBody.add(spacer)
                                    inserted = true
                                }
                                newBody.add(item)
                            }
                            if (!inserted) {
                                if (spacer != null) newBody.add(spacer)
                                newBody.add(projectsHeader)
                            }
                        }

                        val ckuyArgs = Array(ckuyOrderedFields.size) { i ->
                            if (i == 1) newBody else ckuyOrderedFields[i].get(origCkuy)
                        }
                        val newCkuy = ckuyCtor.newInstance(*ckuyArgs)
                        originalCkuyMap[newCkuy] = origCkuy
                        val ckvqArgs = Array(ckvqOrderedFields.size) { i ->
                            if (i == 0) newCkuy else ckvqOrderedFields[i].get(origCkvq)
                        }
                        val newCkvq = ckvqCtor.newInstance(*ckvqArgs)
                        return@intercept chain.proceed(arrayOf(newCkvq, chain.getArg(1), chain.getArg(2)))
                    }.onFailure { t ->
                        xlog(Log.ERROR, "ckwy.g transform error: ${t.javaClass.simpleName}: ${t.message}", t)
                    }

                    chain.proceed()
                }

            // 2. Hook clnp.a(Object) -> QuickLink click ("+ New project")
            runCatching {
                val ckvgClass = Class.forName("clnp", false, cl)
                val ckvgInvoke = ckvgClass.declaredMethods.first { it.name == "a" && it.parameterCount == 1 }.apply {
                    isAccessible = true
                }
                module.hook(ckvgInvoke)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val arg = chain.getArg(0)
                        if (arg != null && arg.javaClass == ckuoClass) {
                            val enumVal = ckuoFieldA.get(arg)
                            val enumName = (enumVal as? Enum<*>)?.name ?: enumVal?.toString()
                            if (enumName == "NEW_SUPERPROJECT" || enumVal === newProjectEnum) {
                                val pair = ensureFreshCache()
                                if (pair?.first?.enabled == true && pair.first.projectsEnabled) {
                                    mainHandler.post { onNewProjectClicked?.invoke() }
                                    return@intercept hvudUnit
                                }
                            }
                        }
                        chain.proceed()
                    }
            }.onFailure { t ->
                xlog(Log.WARN, "clnp.a hook skipped: ${t.message}")
            }

            // 3. Hook cllx.i(guxr, boolean) -> Project folder tap & cllx.j(gvdr, boolean) -> Expanded chat tap
            val cktmClass = Class.forName("cllx", false, cl)
            val cktmG = cktmClass.declaredMethods.first {
                it.parameterCount == 2 && it.parameterTypes[0] == gtakClass && it.parameterTypes[1] == Boolean::class.javaPrimitiveType
            }.apply { isAccessible = true }
            module.hook(cktmG)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val gtak = chain.getArg(0)
                    val id = if (gtak != null) gtakFieldC.get(gtak) as? String else null
                    if (id != null && id.startsWith("gxu_proj_")) {
                        val projId = id.removePrefix("gxu_proj_")
                        mainHandler.post { onProjectFolderClicked?.invoke(projId) }
                        return@intercept null
                    }
                    chain.proceed()
                }

            val cktmH = cktmClass.declaredMethods.first {
                it.parameterCount == 2 && it.parameterTypes[0] == gtglClass && it.parameterTypes[1] == Boolean::class.javaPrimitiveType
            }.apply { isAccessible = true }
            module.hook(cktmH)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val gtgl = chain.getArg(0)
                    val rawE = if (gtgl != null) gtglFieldE.get(gtgl) as? String else null
                    if (rawE != null && rawE.startsWith("gxu_item::")) {
                        val target = syntheticChatTargets[rawE]
                        if (target != null) {
                            val matched = target.matchedGtgl
                                ?: knownThreadsByConvId[target.normConvId]?.gtgl
                                ?: knownThreadsByTitle[target.title.trim().lowercase(Locale.US)]?.gtgl
                            if (matched != null) {
                                return@intercept chain.proceed(arrayOf(matched, false))
                            }
                            if (target.normConvId.isNotEmpty() && !target.normConvId.startsWith("title:")) {
                                val realId = if (target.normConvId.startsWith("c_")) {
                                    target.normConvId
                                } else {
                                    "$observedThreadIdPrefix${target.normConvId}"
                                }
                                val fallbackGtgl = buildGtgl(null, realId, target.title)
                                return@intercept chain.proceed(arrayOf(fallbackGtgl, false))
                            }
                            mainHandler.post { onUnindexedChatClicked?.invoke(target.title) }
                            return@intercept null
                        }
                    }
                    chain.proceed()
                }

            // 3b. Hook cllx.l(gvdr) -> Conversation long-press sheet opener (unwraps synthetic Project items & records target)
            val cktmJ = cktmClass.declaredMethods.firstOrNull {
                it.parameterCount == 1 && it.parameterTypes[0] == gtglClass
            }?.apply { isAccessible = true }
            if (cktmJ != null) {
                module.hook(cktmJ)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val gtgl = chain.getArg(0)
                        if (gtgl != null) {
                            val rawE = (gtglFieldE.get(gtgl) as? String).orEmpty()
                            val rawTitle = (gtglFieldF.get(gtgl) as? String).orEmpty()
                            val realId = if (rawE.startsWith("gxu_item::")) {
                                rawE.split("::").getOrNull(2).orEmpty()
                            } else {
                                rawE
                            }
                            val cleanTitle = rawTitle.trimStart('\u00A0', ' ').trim()
                            latestSheetRawId = realId
                            latestSheetCleanTitle = cleanTitle
                            if (rawE.startsWith("gxu_item::")) {
                                val target = syntheticChatTargets[rawE]
                                val matched = target?.matchedGtgl
                                    ?: knownThreadsByConvId[ProjectStoreState.normalizeConvId(realId)]?.gtgl
                                    ?: knownThreadsByTitle[cleanTitle.lowercase(Locale.US)]?.gtgl
                                if (matched != null) {
                                    return@intercept chain.proceed(arrayOf(matched))
                                }
                                if (realId.isNotEmpty() && !realId.startsWith("title:")) {
                                    val normId = ProjectStoreState.normalizeConvId(realId)
                                    val fallbackId = if (normId.startsWith("c_")) normId else "$observedThreadIdPrefix$normId"
                                    val fallbackGtgl = buildGtgl(null, fallbackId, cleanTitle)
                                    return@intercept chain.proceed(arrayOf(fallbackGtgl))
                                }
                            }
                        }
                        chain.proceed()
                    }
            }

            // 4. Hook clmb.a(Object) -> Section collapse ("projects") & Project folder long-press (clng)
            val cktqClass = Class.forName("clmb", false, cl)
            val cktqInvoke = cktqClass.declaredMethods.first { it.name == "a" && it.parameterCount == 1 }.apply {
                isAccessible = true
            }
            module.hook(cktqInvoke)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val arg = chain.getArg(0)
                    if (arg != null) {
                        if (arg == "projects") {
                            val ctx = appContext
                            if (ctx != null) {
                                val cur = CompanionBridge.loadProjects(ctx)
                                CompanionBridge.saveProjects(ctx, cur.copy(sectionCollapsed = !cur.sectionCollapsed))
                                notifyStateChanged(ctx)
                                return@intercept hvudUnit
                            }
                        } else if (arg.javaClass == ckuvClass) {
                            val gtak = ckuvFieldB.get(arg)
                            val id = if (gtak != null) gtakFieldC.get(gtak) as? String else null
                            if (id != null && id.startsWith("gxu_proj_")) {
                                val projId = id.removePrefix("gxu_proj_")
                                mainHandler.post { onProjectFolderLongClicked?.invoke(projId) }
                                return@intercept hvudUnit
                            }
                        }
                    }
                    chain.proceed()
                }

            // 5. Hook clum.<init> + blzx.h -> Render all 63 deduplicated 960x960 vector icons natively via Compose PainterIcon (`blys`)!
            runCatching {
                val blzxClass = Class.forName("blzx", false, cl)
                val blywClass = Class.forName("blyw", false, cl)
                val blvzClass = Class.forName("blyt", false, cl)
                val blvyClass = Class.forName("blys", false, cl)
                val iojClass = Class.forName("ion", false, cl)
                val ityClass = Class.forName("iuc", false, cl)

                val blvzFieldA = blvzClass.getDeclaredField("a").apply { isAccessible = true }
                val iojCtor = iojClass.getDeclaredConstructor(android.graphics.Bitmap::class.java).apply { isAccessible = true }
                val ityCtor = ityClass.declaredConstructors.first {
                    it.parameterCount == 2 && it.parameterTypes[1] == Long::class.javaPrimitiveType
                }.apply { isAccessible = true }
                val ityFilterField = runCatching { ityClass.getDeclaredField("a").apply { isAccessible = true } }.getOrNull()
                val blvyCtor = blvyClass.declaredConstructors.first {
                    it.parameterCount == 3 &&
                        it.parameterTypes[1] == String::class.java &&
                        it.parameterTypes[2] == Boolean::class.javaPrimitiveType
                }.apply { isAccessible = true }

                fun buildComposePainterIcon(syntheticResId: Int): Any? {
                    composePainterIconCache[syntheticResId]?.let { return it }
                    val spec = ProjectIconCatalog.specForSyntheticResId(syntheticResId) ?: return null
                    val density = appContext?.resources?.displayMetrics?.density ?: 4f
                    val px = (24f * density).roundToInt().coerceIn(48, 144)
                    val bmp = ProjectIconCatalog.getOrRenderMaskBitmap(spec, px)
                    val imageBitmap = iojCtor.newInstance(bmp)
                    val packedSize = (px.toLong() shl 32) or (px.toLong() and 0xFFFFFFFFL)
                    val bitmapPainter = ityCtor.newInstance(imageBitmap, packedSize)
                    runCatching { ityFilterField?.setInt(bitmapPainter, 2) }
                    val painterIcon = blvyCtor.newInstance(bitmapPainter, null, true)
                    composePainterIconCache[syntheticResId] = painterIcon
                    return painterIcon
                }

                val blzxMethodH = blzxClass.declaredMethods.first { m ->
                    m.name == "h" && m.parameterCount == 7 && m.parameterTypes[0] == blywClass
                }.apply { isAccessible = true }
                module.hook(blzxMethodH)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val iconArg = chain.getArg(0)
                        if (iconArg != null && iconArg.javaClass == blvzClass) {
                            val resId = runCatching { blvzFieldA.getInt(iconArg) }.getOrDefault(0)
                            if (resId <= ProjectIconCatalog.SYNTHETIC_BASE_ID) {
                                val painterIcon = runCatching { buildComposePainterIcon(resId) }.getOrNull()
                                if (painterIcon != null) {
                                    val newArgs = Array(7) { idx -> if (idx == 0) painterIcon else chain.getArg(idx) }
                                    return@intercept chain.proceed(newArgs)
                                }
                            }
                        }
                        chain.proceed()
                    }
                isComposePainterIconHookActive = true
                xlog(Log.INFO, "Installed blzx.h Compose PainterIcon vector hook (63 icons)")
            }.onFailure { t ->
                isComposePainterIconHookActive = false
                xlog(Log.WARN, "blzx.h PainterIcon hook skipped, falling back to host folder drawable: ${t.message}")
            }

            runCatching {
                val clbuClass = Class.forName("clum", false, cl)
                val clbuCtor = clbuClass.declaredConstructors.first { ctor ->
                    ctor.parameterCount == 7 &&
                        ctor.parameterTypes[1] == ckuvClass &&
                        ctor.parameterTypes[2] == Int::class.javaPrimitiveType
                }.apply { isAccessible = true }
                val clbuFieldA = clbuClass.getDeclaredField("a").apply { isAccessible = true }
                module.hook(clbuCtor)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val res = chain.proceed()
                        runCatching {
                            val thisObj = chain.thisObject ?: return@runCatching
                            val ckuvArg = chain.getArg(1) ?: return@runCatching
                            val gtak = ckuvFieldB.get(ckuvArg) ?: return@runCatching
                            val gtakId = gtakFieldC.get(gtak) as? String ?: return@runCatching
                            val customId = customProjectDrawableById[gtakId]
                            if (customId != null && customId != 0) {
                                clbuFieldA.setInt(thisObj, customId)
                            }
                        }
                        res
                    }
                xlog(Log.INFO, "Installed clum native icon ID override hook (63 icons)")
            }.onFailure { t ->
                xlog(Log.WARN, "clum icon override hook skipped: ${t.message}")
            }

            sideNavInstalled.set(true)
            isSideNavHookActive = true
            xlog(Log.INFO, "Installed native Compose SideNav Projects hooks successfully")
        }.onFailure { t ->
            xlog(Log.ERROR, "Native SideNav hook error (${t.javaClass.simpleName}: ${t.message})", t)
        }
    }

    /**
     * Hooks SideNav V3 Compose conversation long-press menu (`clca.s` + `clbx` + `ckvk`) so every chat
     * replaces "Add to notebook" (`ckpg.d`) with "Add to project" and supports "Remove from project" (`ckpg.e`).
     */
    private fun installComposeThreadMenuHooks(module: XposedModule, cl: ClassLoader) {
        runCatching {
            val clcaClass = Class.forName("clur", false, cl)
            val clbxClass = Class.forName("cluo", false, cl)
            val ckuwClass = Class.forName("clnh", false, cl)
            val ckvkClass = Class.forName("clns", false, cl)
            val ckphClass = Class.forName("clhv", false, cl)
            val ckpgClass = Class.forName("clhu", false, cl)
            val gtglClass = Class.forName("gvdr", false, cl)
            val hvudClass = Class.forName("hxsm", false, cl)
            val hvudUnit = hvudClass.getDeclaredField("a").apply { isAccessible = true }.get(null)

            val ckpgMove = ckpgClass.getDeclaredField("d").apply { isAccessible = true }.get(null)
            val ckpgRemove = ckpgClass.getDeclaredField("e").apply { isAccessible = true }.get(null)
            val ckphFieldA = ckphClass.getDeclaredField("a").apply { isAccessible = true }
            val ckphCtor = ckphClass.declaredConstructors.first { it.parameterCount == 4 }.apply {
                isAccessible = true
            }

            val clbxFieldD = clbxClass.getDeclaredField("d").apply { isAccessible = true }
            val ckuwFieldB = ckuwClass.getDeclaredField("b").apply { isAccessible = true }
            val gtglFieldE = gtglClass.getDeclaredField("e").apply { isAccessible = true }
            val gtglFieldF = gtglClass.getDeclaredField("f").apply { isAccessible = true }

            val clcaMethodS = clcaClass.declaredMethods.first { m ->
                m.name == "s" &&
                    m.parameterCount == 8 &&
                    m.parameterTypes[0] == List::class.java &&
                    m.parameterTypes[1] == Boolean::class.javaPrimitiveType
            }.apply { isAccessible = true }

            module.hook(clcaMethodS)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val isSheetOpen = chain.getArg(1) as? Boolean ?: false
                    if (isSheetOpen) {
                        val transformedList = runCatching {
                            val pair = ensureFreshCache() ?: return@runCatching null
                            if (!pair.first.enabled || !pair.first.projectsEnabled) return@runCatching null
                            @Suppress("UNCHECKED_CAST")
                            val origList = (chain.getArg(0) as? List<Any?>) ?: return@runCatching null
                            val fnObj = chain.getArg(3)
                            val rawTarget = if (fnObj != null && clbxClass.isInstance(fnObj)) {
                                clbxFieldD.get(fnObj)
                            } else {
                                null
                            }
                            val gtgl = when {
                                rawTarget == null -> null
                                gtglClass.isInstance(rawTarget) -> rawTarget
                                ckuwClass.isInstance(rawTarget) -> ckuwFieldB.get(rawTarget)
                                else -> null
                            }
                            val rawE = if (gtgl != null) (gtglFieldE.get(gtgl) as? String).orEmpty() else ""
                            val rawTitle = if (gtgl != null) (gtglFieldF.get(gtgl) as? String).orEmpty() else ""
                            val realId = if (rawE.startsWith("gxu_item::")) {
                                rawE.split("::").getOrNull(2).orEmpty()
                            } else {
                                rawE
                            }
                            val cleanTitle = rawTitle.trimStart('\u00A0', ' ').trim()

                            val hCtx = appContext
                            val addToProjectTextRes = hCtx?.resources?.getIdentifier(
                                "assistant_chat_threads_chat_add_to_project_menu_description",
                                "string",
                                hCtx.packageName,
                            )?.takeIf { it != 0 } ?: MOVE_TO_PROJECT_TEXT_RES_ID
                            val addToProjectIconRes = hCtx?.resources?.getIdentifier(
                                "assistant_lumi_icons_folder_open_24",
                                "drawable",
                                hCtx.packageName,
                            )?.takeIf { it != 0 } ?: MOVE_TO_PROJECT_ICON_RES_ID
                            val removeFromProjectTextRes = hCtx?.resources?.getIdentifier(
                                "assistant_chat_threads_chat_remove_from_superproject_menu_description",
                                "string",
                                hCtx.packageName,
                            )?.takeIf { it != 0 } ?: REMOVE_FROM_PROJECT_TEXT_RES_ID
                            val removeFromProjectIconRes = hCtx?.resources?.getIdentifier(
                                "assistant_lumi_icons_undo_24",
                                "drawable",
                                hCtx.packageName,
                            )?.takeIf { it != 0 } ?: REMOVE_FROM_PROJECT_ICON_RES_ID

                            val newList = ArrayList<Any?>(origList)
                            val moveItem = ckphCtor.newInstance(
                                ckpgMove,
                                addToProjectTextRes,
                                Integer.valueOf(addToProjectIconRes),
                                299035,
                            )
                            val existingMoveIdx = newList.indexOfFirst { it != null && ckphFieldA.get(it) === ckpgMove }
                            if (existingMoveIdx >= 0) {
                                newList[existingMoveIdx] = moveItem
                            } else {
                                val deleteIdx = newList.indexOfLast {
                                    val act = if (it != null) ckphFieldA.get(it) else null
                                    (act as? Enum<*>)?.name == "DELETE" || act?.toString()?.contains("DELETE") == true
                                }
                                val insertIdx = if (deleteIdx >= 0) deleteIdx else newList.size
                                newList.add(insertIdx, moveItem)
                            }

                            val assigned = if (realId.isNotEmpty() || cleanTitle.isNotEmpty()) {
                                pair.second.findProjectForChat(realId, cleanTitle)
                            } else {
                                null
                            }
                            val existingRemoveIdx = newList.indexOfFirst { it != null && ckphFieldA.get(it) === ckpgRemove }
                            if (assigned != null) {
                                val removeItem = ckphCtor.newInstance(
                                    ckpgRemove,
                                    removeFromProjectTextRes,
                                    Integer.valueOf(removeFromProjectIconRes),
                                    300085,
                                )
                                if (existingRemoveIdx >= 0) {
                                    newList[existingRemoveIdx] = removeItem
                                } else {
                                    val moveIdx = newList.indexOfFirst { it != null && ckphFieldA.get(it) === ckpgMove }
                                    newList.add((moveIdx + 1).coerceIn(0, newList.size), removeItem)
                                }
                            } else if (existingRemoveIdx >= 0 && pair.first.replaceNotebooks) {
                                newList.removeAt(existingRemoveIdx)
                            }
                            newList
                        }.onFailure { t ->
                            xlog(Log.WARN, "clca.s menu transform error: ${t.message}")
                        }.getOrNull()

                        if (transformedList != null) {
                            val newArgs = Array(8) { idx -> if (idx == 0) transformedList else chain.getArg(idx) }
                            return@intercept chain.proceed(newArgs)
                        }
                    }
                    chain.proceed()
                }

            val ckvkCidField = ckvkClass.declaredFields.first { it.type == Int::class.javaPrimitiveType }.apply {
                isAccessible = true
            }
            val ckvkInvoke = ckvkClass.declaredMethods.first { it.name == "invoke" && it.parameterCount == 2 }.apply {
                isAccessible = true
            }
            module.hook(ckvkInvoke)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val thisObj = chain.thisObject
                    val ckpgArg = chain.getArg(0)
                    val gtglArg = chain.getArg(1)
                    if (thisObj != null && ckpgArg != null && gtglArg != null) {
                        val pair = ensureFreshCache()
                        val projectsActive = pair?.first?.enabled == true && pair.first.projectsEnabled
                        val cid = ckvkCidField.getInt(thisObj)
                        val rawE = (gtglFieldE.get(gtglArg) as? String).orEmpty()
                        val rawTitle = (gtglFieldF.get(gtglArg) as? String).orEmpty()
                        val realId = if (rawE.startsWith("gxu_item::")) {
                            rawE.split("::").getOrNull(2).orEmpty()
                        } else {
                            rawE
                        }
                        val cleanTitle = rawTitle.trimStart('\u00A0', ' ').trim()

                        if (projectsActive && ckpgArg === ckpgMove) {
                            val now = System.currentTimeMillis()
                            if (now - lastMoveSheetRequestMs > 250L) {
                                lastMoveSheetRequestMs = now
                                mainHandler.postDelayed({
                                    onMoveThreadRequested?.invoke(realId, cleanTitle)
                                }, 90L)
                            }
                            return@intercept hvudUnit
                        }
                        if (projectsActive && ckpgArg === ckpgRemove) {
                            mainHandler.post {
                                onRemoveThreadFromProject?.invoke(realId, cleanTitle)
                            }
                            return@intercept hvudUnit
                        }
                        if (cid == 0 && rawE.startsWith("gxu_item::")) {
                            val matched = syntheticChatTargets[rawE]?.matchedGtgl
                                ?: knownThreadsByConvId[ProjectStoreState.normalizeConvId(realId)]?.gtgl
                                ?: knownThreadsByTitle[cleanTitle.lowercase(Locale.US)]?.gtgl
                            if (matched != null) {
                                return@intercept chain.proceed(arrayOf(ckpgArg, matched))
                            }
                        }
                    }
                    chain.proceed()
                }

            composeMenuInstalled.set(true)
            xlog(Log.INFO, "Installed native Compose thread menu 'Add to project' hooks (clca.s/ckvk)")
        }.onFailure { t ->
            xlog(Log.WARN, "Compose thread menu hook skipped: ${t.message}")
        }
    }

    private fun installThreadSheetHooks(module: XposedModule, cl: ClassLoader) {
        runCatching {
            val ckppClass = Class.forName("clid", false, cl)
            val ckpwClass = Class.forName("clik", false, cl)
            val gtglClass = Class.forName("gvdr", false, cl)

            val ckppMethodG = ckppClass.getMethod("G")
            val ckppDismiss = ckppClass.getMethod("dismissAllowingStateLoss")
            val ckpwFieldC = ckpwClass.declaredFields.first { it.type == ckppClass }.apply { isAccessible = true }
            val ckpwFieldL = ckpwClass.declaredFields.first { it.type == gtglClass }.apply { isAccessible = true }
            val gtglFieldE = gtglClass.getDeclaredField("e").apply { isAccessible = true }
            val gtglFieldF = gtglClass.getDeclaredField("f").apply { isAccessible = true }

            fun setMaterialButtonIcon(btn: android.widget.Button, iconResId: Int, fallbackKey: String) {
                if (iconResId != 0) {
                    val intIconSetter = btn.javaClass.methods.firstOrNull { m ->
                        (m.name == "x" || m.name == "setIconResource") &&
                            m.parameterCount == 1 &&
                            m.parameterTypes[0] == Int::class.javaPrimitiveType
                    }
                    if (intIconSetter != null && runCatching { intIconSetter.invoke(btn, iconResId); true }.getOrDefault(false)) {
                        return
                    }
                }
                val drawableSetter = btn.javaClass.methods.firstOrNull { m ->
                    (m.name == "w" || m.name == "setIcon") &&
                        m.parameterCount == 1 &&
                        android.graphics.drawable.Drawable::class.java.isAssignableFrom(m.parameterTypes[0])
                }
                if (drawableSetter != null) {
                    val dr = ProjectIconCatalog.createDrawable(btn.context, fallbackKey, sizeDp = 24f)
                    if (dr != null) {
                        runCatching { drawableSetter.invoke(btn, dr) }
                    }
                }
            }

            fun applyProjectActionsToSheet(frag: Any, ckpw: Any, rootView: View) {
                val pair = ensureFreshCache() ?: return
                if (!pair.first.enabled || !pair.first.projectsEnabled) return

                val gtgl = ckpwFieldL.get(ckpw)
                val rawE = if (gtgl != null) (gtglFieldE.get(gtgl) as? String).orEmpty() else ""
                val rawTitle = if (gtgl != null) (gtglFieldF.get(gtgl) as? String).orEmpty() else ""
                val parsedId = if (rawE.startsWith("gxu_item::")) {
                    rawE.split("::").getOrNull(2).orEmpty()
                } else {
                    rawE
                }
                val parsedTitle = rawTitle.trimStart('\u00A0', ' ').trim()
                val rawId = parsedId.ifEmpty { latestSheetRawId }
                val title = parsedTitle.ifEmpty { latestSheetCleanTitle }
                if (rawId.isEmpty() && title.isEmpty()) return

                val ctx = rootView.context
                val folderIconRes = ctx.resources.getIdentifier(
                    "assistant_lumi_icons_folder_open_24",
                    "drawable",
                    ctx.packageName,
                ).takeIf { it != 0 } ?: MOVE_TO_PROJECT_ICON_RES_ID
                val removeIconRes = ctx.resources.getIdentifier(
                    "assistant_lumi_icons_undo_24",
                    "drawable",
                    ctx.packageName,
                )

                val assigned = pair.second.findProjectForChat(rawId, title)

                rootView.findViewById<android.widget.Button>(MOVE_TO_PROJECT_BTN_ID)?.let { moveBtn ->
                    moveBtn.visibility = View.VISIBLE
                    setMaterialButtonIcon(moveBtn, folderIconRes, "folder")
                    moveBtn.text = "Add to project"
                    moveBtn.setOnClickListener {
                        runCatching { ckppDismiss.invoke(frag) }
                        mainHandler.postDelayed({
                            onMoveThreadRequested?.invoke(rawId, title)
                        }, 80L)
                    }
                }

                rootView.findViewById<android.widget.Button>(REMOVE_FROM_PROJECT_BTN_ID)?.let { removeBtn ->
                    if (assigned != null) {
                        removeBtn.visibility = View.VISIBLE
                        if (removeIconRes != 0) {
                            setMaterialButtonIcon(removeBtn, removeIconRes, "folder")
                        }
                        removeBtn.text = "Remove from ${assigned.name}"
                        removeBtn.setOnClickListener {
                            runCatching { ckppDismiss.invoke(frag) }
                            mainHandler.post {
                                onRemoveThreadFromProject?.invoke(rawId, title)
                            }
                        }
                    } else {
                        removeBtn.visibility = View.GONE
                    }
                }
            }

            val onViewCreated = ckppClass.getMethod("onViewCreated", View::class.java, Bundle::class.java)
            module.hook(onViewCreated)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val res = chain.proceed()
                    val frag = chain.thisObject ?: return@intercept res
                    val rootView = chain.getArg(0) as? View ?: return@intercept res
                    val ckpw = runCatching { ckppMethodG.invoke(frag) }.getOrNull() ?: return@intercept res

                    runCatching { applyProjectActionsToSheet(frag, ckpw, rootView) }
                    rootView.post {
                        if (rootView.isAttachedToWindow) {
                            runCatching { applyProjectActionsToSheet(frag, ckpw, rootView) }
                        }
                    }
                    mainHandler.postDelayed({
                        if (rootView.isAttachedToWindow) {
                            runCatching { applyProjectActionsToSheet(frag, ckpw, rootView) }
                        }
                    }, 90L)
                    res
                }

            // Hook clig.a(Object) — the async coroutine state collector inside clid.onViewCreated that
            // otherwise overwrites 2131430500 back to "Add to notebook" (or GONE on Task threads) and hides 2131430495!
            runCatching {
                val ckpsClass = Class.forName("clig", false, cl)
                val ckpwFieldInCkps = ckpsClass.declaredFields.firstOrNull { it.type == ckpwClass }?.apply {
                    isAccessible = true
                }
                val viewFieldInCkps = ckpsClass.declaredFields.firstOrNull {
                    View::class.java.isAssignableFrom(it.type)
                }?.apply { isAccessible = true }
                val ckpsMethods = ckpsClass.declaredMethods.filter { m ->
                    m.parameterCount == 1 && !m.isBridge && !m.isSynthetic
                }
                for (m in ckpsMethods) {
                    m.isAccessible = true
                    module.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            val res = chain.proceed()
                            runCatching {
                                val thisObj = chain.thisObject ?: return@runCatching
                                val ckpw = ckpwFieldInCkps?.get(thisObj) ?: return@runCatching
                                val rootView = viewFieldInCkps?.get(thisObj) as? View ?: return@runCatching
                                val frag = ckpwFieldC.get(ckpw) ?: return@runCatching
                                applyProjectActionsToSheet(frag, ckpw, rootView)
                            }.onFailure { e ->
                                xlog(Log.WARN, "ckps post-apply error: ${e.message}")
                            }
                            res
                        }
                }
                xlog(Log.INFO, "Installed ckps async state collector hook (${ckpsMethods.size} methods)")
            }.onFailure { t ->
                xlog(Log.WARN, "ckps hook skipped: ${t.message}")
            }

            threadSheetInstalled.set(true)
            xlog(Log.INFO, "Installed native thread bottom-sheet 'Add to project / Remove' hooks")
        }.onFailure { t ->
            xlog(Log.WARN, "Thread sheet hook skipped: ${t.message}")
        }
    }

    private fun installAutoHighHooks(module: XposedModule, cl: ClassLoader) {
        runCatching {
            val bdnpClass = Class.forName("bdnr", false, cl)
            val bdnmClass = Class.forName("bdnp", false, cl)
            val bdsuClass = Class.forName("bdsu", false, cl)
            val bdstClass = Class.forName("bdst", false, cl)
            val aoekClass = Class.forName("aojc", false, cl)
            val bcypClass = Class.forName("bcys", false, cl)
            val modeVmClass = Class.forName(
                "com.google.android.apps.search.assistant.surfaces.voice.robin.ui.chat.ModeSelectorViewModel",
                false,
                cl,
            )

            val bdnpFieldG = bdnpClass.getDeclaredField("g").apply { isAccessible = true }
            val bdnpFieldL = bdnpClass.getDeclaredField("l").apply { isAccessible = true }
            val modeVmFieldP = modeVmClass.getDeclaredField("o").apply { isAccessible = true }

            val bdnmFieldB = bdnmClass.getDeclaredField("b").apply { isAccessible = true }
            val bdnmFieldG = bdnmClass.getDeclaredField("g").apply { isAccessible = true }
            val bdnmFieldI = bdnmClass.getDeclaredField("i").apply { isAccessible = true }

            val bdsuFieldA = bdsuClass.getDeclaredField("a").apply { isAccessible = true }
            val bdsuFieldB = bdsuClass.getDeclaredField("b").apply { isAccessible = true }

            val bdstFieldA = bdstClass.getDeclaredField("a").apply { isAccessible = true }
            val bdstFieldB = bdstClass.getDeclaredField("b").apply { isAccessible = true }
            val bdstFieldC = bdstClass.getDeclaredField("c").apply { isAccessible = true }
            val bdstFieldH = bdstClass.getDeclaredField("h").apply { isAccessible = true }

            val aoekCtor: Constructor<*> = aoekClass.declaredConstructors.first {
                it.parameterCount == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType
            }.apply { isAccessible = true }
            val bcypCtor: Constructor<*> = bcypClass.declaredConstructors.first {
                it.parameterCount == 2 && it.parameterTypes[1] == Int::class.javaPrimitiveType
            }.apply { isAccessible = true }
            val bcypInvoke: Method = bcypClass.declaredMethods.first {
                it.name == "invoke" && it.parameterCount == 2
            }.apply { isAccessible = true }

            val invokeSuspend = bdnpClass.getDeclaredMethod("invokeSuspend", Any::class.java).apply {
                isAccessible = true
            }

            module.hook(invokeSuspend)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val bdnm = chain.proceed() ?: return@intercept null
                    runCatching {
                        val settings = ensureFreshCache()?.first ?: return@runCatching
                        val targetLevel = settings.normalizedThinkingLevel
                        if (!settings.enabled || targetLevel == CompanionSettings.LEVEL_OFF) return@runCatching
                        if (!bdnmFieldI.getBoolean(bdnm)) return@runCatching

                        val thisBdnp = chain.thisObject ?: return@runCatching
                        val surfaceObj = bdnpFieldL.get(thisBdnp)
                        val surfaceStr = ((surfaceObj as? Enum<*>)?.name ?: surfaceObj?.toString()).orEmpty()
                        if (surfaceStr.contains("TASK", ignoreCase = true) ||
                            surfaceStr.contains("AGENT", ignoreCase = true) ||
                            onIsTaskModeActive?.invoke() == true
                        ) {
                            return@runCatching
                        }

                        val bdsu = bdnmFieldG.get(bdnm) ?: return@runCatching
                        @Suppress("UNCHECKED_CAST")
                        val options = bdsuFieldB.get(bdsu) as? List<Any?> ?: return@runCatching
                        if (options.isEmpty()) return@runCatching

                        fun matchesTarget(title: String): Boolean {
                            return when (targetLevel) {
                                CompanionSettings.LEVEL_MEDIUM ->
                                    title.equals("Medium", ignoreCase = true) ||
                                        title == "中" ||
                                        Regex("""^(?:medium|中)\b""", RegexOption.IGNORE_CASE).containsMatchIn(title)
                                else ->
                                    title.equals("High", ignoreCase = true) ||
                                        title == "高" ||
                                        Regex("""^(?:high|高)\b""", RegexOption.IGNORE_CASE).containsMatchIn(title)
                            }
                        }

                        val targetOpt = options.filterNotNull().firstOrNull { opt ->
                            val disabled = bdstFieldH.getBoolean(opt)
                            val title = (bdstFieldC.get(opt) as? String)?.trim().orEmpty()
                            !disabled && matchesTarget(title)
                        } ?: return@runCatching

                        val selectedOpt = bdsuFieldA.get(bdsu)
                        val curId = if (selectedOpt != null) bdstFieldA.getInt(selectedOpt) else -1
                        val curTitle = if (selectedOpt != null) (bdstFieldC.get(selectedOpt) as? String)?.trim().orEmpty() else ""
                        val targetId = bdstFieldA.getInt(targetOpt)
                        val routingVariantId = (bdstFieldB.get(targetOpt) as? String).orEmpty()

                        val modeVm = bdnpFieldG.get(thisBdnp) ?: return@runCatching
                        val chatCtrl = modeVmFieldP.get(modeVm)?.toString().orEmpty()
                        val modeCfgHash = bdnmFieldB.get(bdnm)?.hashCode() ?: 0
                        val scopeKey = "${System.identityHashCode(modeVm)}::$chatCtrl::$modeCfgHash::$targetLevel"

                        if (curId == targetId || matchesTarget(curTitle)) {
                            autoHighSwitchedScopes.add(scopeKey)
                            return@runCatching
                        }

                        if (autoHighSwitchedScopes.add(scopeKey)) {
                            mainHandler.post {
                                runCatching {
                                    val aoek = aoekCtor.newInstance(targetId)
                                    val invoker = bcypCtor.newInstance(modeVm, 19)
                                    bcypInvoke.invoke(invoker, aoek, routingVariantId)
                                    xlog(Log.INFO, "NativeAutoThinking: silently switched '$curTitle' -> '$targetLevel' ($scopeKey)")
                                }.onFailure { e ->
                                    xlog(Log.WARN, "NativeAutoThinking invoke failed: ${e.message}")
                                }
                            }
                        }
                    }
                    bdnm
                }

            autoHighInstalled.set(true)
            isAutoHighHookActive = true
            xlog(Log.INFO, "Installed silent native ModeSelectorViewModel Auto High hook")
        }.onFailure { t ->
            xlog(Log.WARN, "Native Auto High hook unavailable: ${t.message}")
        }
    }

    private fun installQuotaHooks(module: XposedModule, cl: ClassLoader) {
        runCatching {
            val clfqClass = Class.forName("clyi", false, cl)
            val clggClass = Class.forName("clyy", false, cl)
            val clgcClass = Class.forName("clyu", false, cl)

            val clfqCtor = clfqClass.declaredConstructors.first { it.parameterCount == 3 }.apply { isAccessible = true }
            val clfqFieldA = clfqClass.getDeclaredField("a").apply { isAccessible = true }

            val clggFieldA = clggClass.getDeclaredField("a").apply { isAccessible = true }
            val clggFieldE = clggClass.getDeclaredField("e").apply { isAccessible = true }

            val clgcFieldB = clgcClass.getDeclaredField("b").apply { isAccessible = true }
            val clgcFieldC = clgcClass.getDeclaredField("c").apply { isAccessible = true }
            val clgcFieldD = clgcClass.getDeclaredField("d").apply { isAccessible = true }
            val clgcFieldF = clgcClass.getDeclaredField("f").apply { isAccessible = true }

            module.hook(clfqCtor)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val res = chain.proceed()
                    runCatching {
                        val clfq = chain.thisObject ?: return@runCatching
                        val clgg = clfqFieldA.get(clfq) ?: return@runCatching
                        val tier = (clggFieldA.get(clgg) as? String).orEmpty().trim()
                        @Suppress("UNCHECKED_CAST")
                        val gxuList = clggFieldE.get(clgg) as? List<Any?> ?: return@runCatching

                        var fiveHour: QuotaWindow? = null
                        var weekly: QuotaWindow? = null

                        for (item in gxuList.filterNotNull()) {
                            if (item.javaClass != clgcClass) continue
                            val rawPct = clgcFieldB.getFloat(item)
                            val usedPct = (if (rawPct <= 1.001f) rawPct * 100f else rawPct)
                                .roundToInt()
                                .coerceIn(0, 100)
                            val resetLabel = (clgcFieldC.get(item) as? String)?.trim()?.takeIf { it.isNotEmpty() }
                            val poolEnum = clgcFieldD.get(item)
                            val poolName = ((poolEnum as? Enum<*>)?.name ?: poolEnum?.toString()).orEmpty()
                            val instantObj = clgcFieldF.get(item)
                            val resetAtMs = instantObj?.let { inst ->
                                runCatching {
                                    inst.javaClass.getMethod("toEpochMilli").invoke(inst) as? Long
                                }.getOrNull()?.takeIf { it > 0L }
                            }
                            val win = QuotaWindow(usedPct = usedPct, resetAtMs = resetAtMs, resetLabel = resetLabel)
                            when {
                                poolName.contains("FIVE_HOUR", ignoreCase = true) || poolEnum?.toString() == "b" -> {
                                    fiveHour = win
                                }
                                poolName.contains("WEEKLY", ignoreCase = true) || poolEnum?.toString() == "c" -> {
                                    weekly = win
                                }
                            }
                        }

                        if (fiveHour != null || weekly != null) {
                            val snap = QuotaSnapshot(
                                tier = tier,
                                fiveHour = fiveHour,
                                weekly = weekly,
                                fetchedAtMs = System.currentTimeMillis(),
                                source = "native_viewmodel",
                            )
                            appContext?.let { CompanionBridge.saveQuota(it, snap) }
                            xlog(
                                Log.INFO,
                                "Captured UsageLimitsViewModel quota: tier=$tier 5h=${fiveHour?.usedPct}% 7d=${weekly?.usedPct}%",
                            )
                            mainHandler.post { onQuotaCaptured?.invoke(snap) }
                        }
                    }.onFailure { e ->
                        xlog(Log.WARN, "clfq quota capture error: ${e.message}")
                    }
                    res
                }

            // Capture Hilt's ViewModelCImpl (`xtx.aS()`) Provider<UsageLimitsViewModel> automatically on Robin startup
            runCatching {
                val xtyClass = Class.forName("xtx", false, cl)
                val mapMethods = xtyClass.declaredMethods.filter { m ->
                    m.parameterCount == 0 && Map::class.java.isAssignableFrom(m.returnType)
                }
                for (mapMethod in mapMethods) {
                    mapMethod.isAccessible = true
                    module.hook(mapMethod)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            val mapRes = chain.proceed()
                            runCatching {
                                val map = mapRes as? Map<*, *> ?: return@runCatching
                                val provider = map[USAGE_LIMITS_VM_CLASS] ?: return@runCatching
                                val isNewProvider = latestUsageLimitsProvider !== provider
                                latestUsageLimitsProvider = provider
                                if (isNewProvider) {
                                    val shouldSchedule = System.currentTimeMillis() - lastQuotaRefreshAtMs > 45_000L
                                    if (shouldSchedule) {
                                        xlog(Log.INFO, "Captured Hilt UsageLimitsViewModel provider from xty.${mapMethod.name}()")
                                        mainHandler.postDelayed({
                                            val s = ensureFreshCache()?.first
                                            if (s == null || (s.enabled && s.quotaCardEnabled)) {
                                                triggerBackgroundQuotaRefresh(activity = null, force = false)
                                            }
                                        }, 950L)
                                    }
                                }
                            }
                            mapRes
                        }
                }
                xlog(Log.INFO, "Installed Hilt ViewModelCImpl (xty) provider hook (${mapMethods.size} map methods)")
            }.onFailure { t ->
                xlog(Log.WARN, "xty Hilt provider hook skipped: ${t.message}")
            }

            quotaInstalled.set(true)
            xlog(Log.INFO, "Installed native UsageLimitsViewModel (clfq) quota hook")
        }.onFailure { t ->
            xlog(Log.WARN, "Native quota hook unavailable: ${t.message}")
        }
    }
}
