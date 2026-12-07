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
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Version-independent native Jetpack Compose & ViewModel hooks for Google App (Gemini / Robin),
 * powered by [RobinDexResolver] (DexKit C++ auto-deobfuscation + per-version disk cache) and
 * dynamic `Resources.getIdentifier` lookup — zero hardcoded obfuscated names or resource IDs.
 */
object NativeRobinHooks {
    private const val TAG = "GeminiCompanion"
    private const val MODE_SELECTOR_VM_CLASS =
        "com.google.android.apps.search.assistant.surfaces.voice.robin.ui.chat.ModeSelectorViewModel"
    private const val USAGE_LIMITS_VM_CLASS =
        "com.google.android.apps.search.assistant.surfaces.voice.robin.ui.usagelimits.UsageLimitsViewModel"
    private const val CUSTOMIZE_VM_CLASS =
        "com.google.android.apps.search.assistant.surfaces.voice.robin.ui.customize.CustomizeViewModel"

    data class FoldedQuickLink(
        val enumName: String,
        val displayLabel: String,
        val ckuo: Any,
    )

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
    private val customizeConnectorsInstalled = AtomicBoolean(false)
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
    var isQuotaHookActive: Boolean = false
        private set

    @Volatile
    var activeHookSummary: String = ""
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
    private val resIdCache = ConcurrentHashMap<String, Int>()
    private val instanceFieldsCache = ConcurrentHashMap<Class<*>, Array<Field>>()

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

    @Volatile
    private var latestCustomizeCkuo: Any? = null

    @Volatile
    private var pendingOpenConnectorsTabAtMs: Long = 0L

    val foldedQuickLinks: java.util.concurrent.CopyOnWriteArrayList<FoldedQuickLink> =
        java.util.concurrent.CopyOnWriteArrayList()

    private val TOP_NAV_KEEP_ENUMS = setOf(
        "NEW_CHAT",
        "SCHEDULED",
        "NEW_SUPERPROJECT",
        "ADD_PROJECT",
        "NOTEBOOKS",
        "ALL_NOTEBOOKS",
        "SUPERPROJECTS",
        "SEARCH_CHAT",
    )

    private fun friendlyQuickLinkLabel(enumName: String): String = when (enumName.uppercase(Locale.US)) {
        "LIBRARY" -> "Library"
        "IMAGES" -> "Images"
        "CUSTOMIZE" -> "Customize"
        "VIDEOS" -> "Videos"
        "GEMS" -> "Gems"
        "DISCOVER" -> "Discover"
        "LEARNING" -> "Learning"
        "YOUR_DAY" -> "Your day"
        "TASKS" -> "Tasks"
        "AGENT_SPARK" -> "Tasks"
        "BUSINESS" -> "Business"
        "FINANCES" -> "Finances"
        "VEGA" -> "Vega"
        "NEW_SPACE" -> "New space"
        else -> enumName.lowercase(Locale.US)
            .split('_')
            .filter { it.isNotBlank() }
            .joinToString(" ") { w -> w.replaceFirstChar { it.titlecase(Locale.US) } }
    }

    private val unsafeInstance: Any? by lazy {
        runCatching {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        }.getOrNull()
    }

    private val allocateInstanceMethod: Method? by lazy {
        runCatching {
            unsafeInstance?.javaClass?.getMethod("allocateInstance", Class::class.java)?.apply {
                isAccessible = true
            }
        }.getOrNull()
    }

    /**
     * Shallow-clones any Kotlin `data class` instance on ART without invoking its constructor,
     * making `ThreadsIaScreenV3Args` and `SideNavUiStateV3` transforms immune to field count
     * or constructor parameter reordering across Google App updates.
     */
    private fun shallowClone(src: Any): Any {
        val cls = src.javaClass
        val alloc = allocateInstanceMethod ?: error("Unsafe.allocateInstance unavailable")
        val copy = alloc.invoke(unsafeInstance, cls) ?: error("allocateInstance returned null for ${cls.name}")
        val fields = instanceFieldsCache.getOrPut(cls) {
            generateSequence<Class<*>>(cls) { it.superclass }
                .takeWhile { it != Any::class.java }
                .flatMap { c ->
                    c.declaredFields.asSequence()
                        .filter { !Modifier.isStatic(it.modifiers) }
                        .onEach { it.isAccessible = true }
                }
                .toList()
                .toTypedArray()
        }
        for (f in fields) {
            when (f.type) {
                Boolean::class.javaPrimitiveType -> f.setBoolean(copy, f.getBoolean(src))
                Int::class.javaPrimitiveType -> f.setInt(copy, f.getInt(src))
                Long::class.javaPrimitiveType -> f.setLong(copy, f.getLong(src))
                Float::class.javaPrimitiveType -> f.setFloat(copy, f.getFloat(src))
                Double::class.javaPrimitiveType -> f.setDouble(copy, f.getDouble(src))
                Byte::class.javaPrimitiveType -> f.setByte(copy, f.getByte(src))
                Short::class.javaPrimitiveType -> f.setShort(copy, f.getShort(src))
                Char::class.javaPrimitiveType -> f.setChar(copy, f.getChar(src))
                else -> f.set(copy, f.get(src))
            }
        }
        return copy
    }

    private fun resolveResId(ctx: Context?, defType: String, vararg names: String): Int {
        val c = ctx ?: return 0
        for (name in names) {
            val cacheKey = "$defType:$name"
            resIdCache[cacheKey]?.let { if (it != 0) return it }
            val id = runCatching {
                c.resources.getIdentifier(name, defType, c.packageName)
            }.getOrDefault(0)
            if (id != 0) {
                resIdCache[cacheKey] = id
                return id
            }
        }
        return 0
    }

    private fun Class<*>.instanceFieldsOfType(type: Class<*>?): List<Field> =
        declaredFields.filter { !Modifier.isStatic(it.modifiers) && it.type == type }
            .onEach { it.isAccessible = true }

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

    fun triggerQuickLink(ckuo: Any): Boolean {
        val handler = latestQuickLinkHandler ?: return false
        val invokeMethod = latestQuickLinkInvoke ?: return false
        return runCatching {
            invokeMethod.invoke(handler, ckuo)
            true
        }.onFailure { t ->
            xlog(Log.WARN, "triggerQuickLink failed: ${t.message}")
        }.getOrDefault(false)
    }

    fun triggerConnectorsSettings(): Boolean {
        val ckuo = latestCustomizeCkuo ?: foldedQuickLinks.firstOrNull {
            it.enumName.equals("CUSTOMIZE", ignoreCase = true)
        }?.ckuo ?: return false
        pendingOpenConnectorsTabAtMs = System.currentTimeMillis()
        val ok = triggerQuickLink(ckuo)
        if (!ok) pendingOpenConnectorsTabAtMs = 0L
        return ok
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

    fun triggerBackgroundQuotaRefresh(activity: Activity? = null, force: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        if (!force && now - lastQuotaRefreshAtMs < 45_000L) return true
        val ctx = activity ?: appContext ?: return false
        val cl = ctx.classLoader ?: return false
        lastQuotaRefreshAtMs = now

        return runCatching {
            val vmClass = Class.forName(USAGE_LIMITS_VM_CLASS, false, cl)

            val vm: Any = run {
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
                    val provider = latestUsageLimitsProvider
                        ?: error("No Hilt Fragment or UsageLimitsViewModel provider ready yet")
                    val existing = if (cachedProviderOwner === provider) cachedProviderVm else null
                    if (existing != null) {
                        existing
                    } else {
                        val getMethod = provider.javaClass.methods.firstOrNull { m ->
                            m.parameterCount == 0 &&
                                m.returnType == Any::class.java &&
                                m.name != "toString" &&
                                m.name != "clone"
                        } ?: error("No provider getter on ${provider.javaClass.name}")
                        val created = getMethod.invoke(provider)
                            ?: error("Hilt provider returned null UsageLimitsViewModel")
                        cachedProviderOwner = provider
                        cachedProviderVm = created
                        created
                    }
                }
            }

            val fetchMethod = vmClass.declaredMethods.first { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.parameterCount == 1 &&
                    m.parameterTypes[0] == Context::class.java &&
                    m.returnType == Void.TYPE
            }.apply { isAccessible = true }
            fetchMethod.invoke(vm, ctx)
            xlog(
                Log.INFO,
                "Triggered background UsageLimitsViewModel.${fetchMethod.name}(Context) refresh (force=$force, viaProvider=${latestUsageLimitsProvider != null})",
            )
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
    var onMoreNavClicked: (() -> Unit)? = null

    @Volatile
    var onQuotaCaptured: ((QuotaSnapshot) -> Unit)? = null

    @Volatile
    var onIsTaskModeActive: (() -> Boolean)? = null

    @Volatile
    private var cachedSettings: CompanionSettings? = null

    @Volatile
    private var cachedProjects: ProjectStoreState? = null

    @Volatile
    private var lastCacheLoadMs: Long = 0L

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

    fun install(module: XposedModule, classLoader: ClassLoader, processName: String = "") {
        xposedRef = module
        if (!RobinDexResolver.isRobinEligibleProcess(processName)) return
        val ctx = appContext ?: return
        if (sideNavInstalled.get() && composeMenuInstalled.get() && threadSheetInstalled.get() &&
            autoHighInstalled.get() && quotaInstalled.get()
        ) {
            return
        }

        val map = RobinDexResolver.resolveOrScan(ctx, classLoader, ::xlog) ?: return
        if (!sideNavInstalled.get()) installSideNavHooks(module, classLoader, map)
        if (!composeMenuInstalled.get()) installComposeThreadMenuHooks(module, classLoader, map)
        if (!threadSheetInstalled.get()) installThreadSheetHooks(module, classLoader, map)
        if (!autoHighInstalled.get()) installAutoHighHooks(module, classLoader, map)
        if (!quotaInstalled.get()) installQuotaHooks(module, classLoader, map)
        if (!customizeConnectorsInstalled.get()) installCustomizeConnectorsTabHook(module, classLoader)

        val okCount = listOf(
            sideNavInstalled.get(),
            composeMenuInstalled.get(),
            threadSheetInstalled.get(),
            autoHighInstalled.get(),
            quotaInstalled.get(),
        ).count { it }
        activeHookSummary = "DexKit $okCount/5 (${map.hostVersionName})"
    }

    private fun findStateGetterMethod(mutableStateClass: Class<*>): Method? {
        val visited = HashSet<Class<*>>()
        val queue = ArrayDeque<Class<*>>()
        var cur: Class<*>? = mutableStateClass
        while (cur != null && cur != Any::class.java) {
            cur.interfaces.forEach { queue.add(it) }
            cur = cur.superclass
        }
        var stateIfaceMethod: Method? = null
        while (queue.isNotEmpty()) {
            val iface = queue.removeFirst()
            if (!visited.add(iface)) continue
            iface.interfaces.forEach { queue.add(it) }
            val nonStatic = iface.declaredMethods.filter { !Modifier.isStatic(it.modifiers) && !it.isDefault }
            if (nonStatic.size == 1 && nonStatic[0].parameterCount == 0 && nonStatic[0].returnType == Any::class.java) {
                stateIfaceMethod = nonStatic[0]
            }
        }
        if (stateIfaceMethod != null) {
            return runCatching { mutableStateClass.getMethod(stateIfaceMethod.name).apply { isAccessible = true } }.getOrNull()
        }
        return mutableStateClass.declaredMethods.firstOrNull {
            !Modifier.isStatic(it.modifiers) && it.parameterCount == 0 && it.returnType == Any::class.java
        }?.apply { isAccessible = true }
    }

    private fun installSideNavHooks(module: XposedModule, cl: ClassLoader, map: RobinHookMap) {
        runCatching {
            val ckwyClass = Class.forName(map.sideNavComposeClass, false, cl)
            val ckvqClass = Class.forName(map.screenArgsClass, false, cl)
            val ckuyClass = Class.forName(map.uiStateClass, false, cl)
            val ckupClass = Class.forName(map.sectionHeaderClass, false, cl)
            val ckuoClass = Class.forName(map.quickLinkClass, false, cl)
            val ckunClass = Class.forName(map.quickLinkEnumClass, false, cl)
            val ckuvClass = Class.forName(map.folderItemClass, false, cl)
            val ckuwClass = Class.forName(map.threadItemClass, false, cl)
            val ckutClass = map.spacerItemClass.takeIf { it.isNotEmpty() }?.let { Class.forName(it, false, cl) }
            val ckurClass = map.settingsItemClass.takeIf { it.isNotEmpty() }?.let { Class.forName(it, false, cl) }
            val hvudClass = Class.forName(map.kotlinUnitClass, false, cl)
            val hvudUnit = hvudClass.declaredFields.first {
                Modifier.isStatic(it.modifiers) && it.type == hvudClass
            }.apply { isAccessible = true }.get(null)

            // Compose MutableState<Int> in host ClassLoader for instant recomposition
            if (map.mutableStateClass.isNotEmpty() && map.structuralPolicyClass.isNotEmpty()) {
                runCatching {
                    val hviClass = Class.forName(map.mutableStateClass, false, cl)
                    val hwbClass = Class.forName(map.structuralPolicyClass, false, cl)
                    val structuralPolicy = hwbClass.declaredFields.first {
                        Modifier.isStatic(it.modifiers) && it.type == hwbClass
                    }.apply { isAccessible = true }.get(null)
                    val ctor = hviClass.declaredConstructors.first { it.parameterCount == 2 }.apply { isAccessible = true }
                    val stateObj = ctor.newInstance(Integer.valueOf(0), structuralPolicy)
                    val getter = findStateGetterMethod(hviClass)
                    val setter = hviClass.declaredMethods.first {
                        !Modifier.isStatic(it.modifiers) &&
                            it.parameterCount == 1 &&
                            it.parameterTypes[0] == Any::class.java &&
                            it.returnType == Void.TYPE
                    }.apply { isAccessible = true }
                    if (getter != null) {
                        composeRevisionState = stateObj
                        stateGetMethod = getter
                        stateSetMethod = setter
                        xlog(Log.INFO, "Initialized Compose MutableState recomposition bridge (${hviClass.name}.${getter.name}/${setter.name})")
                    }
                }.onFailure { t ->
                    xlog(Log.WARN, "Compose MutableState bridge unavailable: ${t.javaClass.simpleName}: ${t.message}")
                }
            }

            val ckvqUiStateField = ckvqClass.instanceFieldsOfType(ckuyClass).first()
            val ckvqAllInstanceFields = ckvqClass.declaredFields
                .filter { !Modifier.isStatic(it.modifiers) }
                .onEach { it.isAccessible = true }

            val ckuyListFields = ckuyClass.instanceFieldsOfType(List::class.java)
            require(ckuyListFields.size >= 3) { "Expected >=3 List fields on ${ckuyClass.name}, got ${ckuyListFields.size}" }
            val ckuyHeaderField = ckuyListFields[0]
            val ckuyBodyField = ckuyListFields[1]
            val ckuyFooterField = ckuyListFields[2]

            val ckupIdField = ckupClass.instanceFieldsOfType(String::class.java).first()
            val ckupTextResField = ckupClass.instanceFieldsOfType(Int::class.javaPrimitiveType).first()
            val ckupChildrenField = ckupClass.instanceFieldsOfType(List::class.java).first()
            val ckupBoolFields = ckupClass.instanceFieldsOfType(Boolean::class.javaPrimitiveType)
            val ckupCtor7 = ckupClass.declaredConstructors.firstOrNull {
                it.parameterCount == 7 &&
                    it.parameterTypes[0] == String::class.java &&
                    it.parameterTypes[1] == Int::class.javaPrimitiveType
            }?.apply { isAccessible = true }

            val newProjectEnum = ckunClass.enumConstants?.firstOrNull { (it as? Enum<*>)?.name == "NEW_SUPERPROJECT" }
                ?: error("NEW_SUPERPROJECT enum constant missing on ${ckunClass.name}")
            val newChatEnum = ckunClass.enumConstants?.firstOrNull { (it as? Enum<*>)?.name == "NEW_CHAT" }

            val ckuoTypeField = ckuoClass.instanceFieldsOfType(ckunClass).first()
            val ckuoBoolFields = ckuoClass.instanceFieldsOfType(Boolean::class.javaPrimitiveType)
            val ckuoCtor12 = ckuoClass.declaredConstructors.firstOrNull {
                it.parameterCount == 12 &&
                    it.parameterTypes[0] == ckunClass &&
                    it.parameterTypes[7] != String::class.java
            }?.apply { isAccessible = true }

            val ckvgClassRef = map.quickLinkClickClass.takeIf { it.isNotEmpty() }?.let {
                runCatching { Class.forName(it, false, cl) }.getOrNull()
            }
            val ckvgInvokeRef = ckvgClassRef?.declaredMethods?.firstOrNull {
                !Modifier.isStatic(it.modifiers) && it.parameterCount == 1 && !it.isBridge && !it.isSynthetic
            }?.apply { isAccessible = true }
            if (ckvgInvokeRef != null) {
                latestQuickLinkInvoke = ckvgInvokeRef
            }

            val ckuvCtor = ckuvClass.declaredConstructors.first {
                it.parameterCount == 4 && it.parameterTypes[0] == Boolean::class.javaPrimitiveType
            }.apply { isAccessible = true }
            val gtakClass = ckuvCtor.parameterTypes[1]
            val ckuvFieldB = ckuvClass.instanceFieldsOfType(gtakClass).first()

            val ckuwCtor = ckuwClass.declaredConstructors.first {
                it.parameterCount == 6 && it.parameterTypes[0] == Boolean::class.javaPrimitiveType
            }.apply { isAccessible = true }
            val gtglClass = ckuwCtor.parameterTypes[1]
            val ckuwFieldA = ckuwClass.instanceFieldsOfType(Boolean::class.javaPrimitiveType).first()
            val ckuwFieldB = ckuwClass.instanceFieldsOfType(gtglClass).first()

            val ckurStringFields = ckurClass?.instanceFieldsOfType(String::class.java).orEmpty()

            fun obtainSpacer(existingBody: List<Any?>): Any? {
                if (ckutClass == null) return null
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

            // Protobuf builders for ClientProject (gtakClass) and Conversation (gtglClass)
            val gtakDefault = gtakClass.declaredFields.first {
                Modifier.isStatic(it.modifiers) && it.type == gtakClass
            }.apply { isAccessible = true }.get(null)
            val gtakCreateBuilder = gtakClass.getMethod("createBuilder")
            val gtakIntFields = gtakClass.instanceFieldsOfType(Int::class.javaPrimitiveType)
            val gtakStrFields = gtakClass.instanceFieldsOfType(String::class.java)
            val gtakBoolFields = gtakClass.instanceFieldsOfType(Boolean::class.javaPrimitiveType)
            val gtakBitField0 = gtakIntFields.getOrNull(0)
            val gtakIdField = gtakStrFields[0]
            val gtakTitleField = gtakStrFields[1]
            val gtakUnreadField = gtakBoolFields.getOrNull(0)
            val gtakIconIdField = gtakIntFields.getOrNull(1)

            val gtglDefault = gtglClass.declaredFields.first {
                Modifier.isStatic(it.modifiers) && it.type == gtglClass
            }.apply { isAccessible = true }.get(null)
            val gtglCreateBuilder = gtglClass.getMethod("createBuilder")
            val gtglToBuilder = gtglClass.getMethod("toBuilder")
            val gtglBitField0 = gtglClass.instanceFieldsOfType(Int::class.javaPrimitiveType).firstOrNull()
            val gtglStrFields = gtglClass.instanceFieldsOfType(String::class.java)
            val gtglIdField = gtglStrFields[0]
            val gtglTitleField = gtglStrFields[1]

            fun buildGtak(id: String, displayTitle: String, iconId: Int): Any {
                val builder = gtakCreateBuilder.invoke(gtakDefault)!!
                val builderClass = builder.javaClass
                builderClass.getMethod("copyOnWrite").invoke(builder)
                val instField = generateSequence<Class<*>>(builderClass) { it.superclass }
                    .mapNotNull { runCatching { it.getDeclaredField("instance") }.getOrNull() }
                    .first()
                instField.isAccessible = true
                val inst = instField.get(builder)
                gtakIdField.set(inst, id)
                gtakTitleField.set(inst, displayTitle)
                gtakUnreadField?.setBoolean(inst, false)
                gtakIconIdField?.setInt(inst, iconId)
                gtakBitField0?.setInt(inst, gtakBitField0.getInt(inst) or 0xFFF)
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
                gtglIdField.set(inst, threadId)
                gtglTitleField.set(inst, title)
                gtglBitField0?.setInt(inst, gtglBitField0.getInt(inst) or 0x7)
                return builderClass.getMethod("build").invoke(builder)!!
            }

            fun buildQuickLink(enumVal: Any, templateItem: Any?): Any {
                if (ckuoCtor12 != null) {
                    runCatching {
                        return ckuoCtor12.newInstance(
                            enumVal,
                            false, true, false, false, false, false,
                            null, null, null, null, 1,
                        )
                    }
                }
                if (templateItem != null) {
                    val cloned = shallowClone(templateItem)
                    ckuoTypeField.set(cloned, enumVal)
                    ckuoBoolFields.forEachIndexed { idx, f -> f.setBoolean(cloned, idx == 1) }
                    return cloned
                }
                error("Cannot instantiate QuickLink (${ckuoClass.name})")
            }

            fun buildProjectsSectionHeader(
                titleResId: Int,
                collapsed: Boolean,
                children: List<Any>,
                templateHeader: Any?,
            ): Any {
                if (ckupCtor7 != null) {
                    runCatching {
                        return ckupCtor7.newInstance(
                            "projects",
                            titleResId,
                            collapsed,
                            children,
                            null,
                            emptyList<Any>(),
                            false,
                        )
                    }
                }
                if (templateHeader != null) {
                    val cloned = shallowClone(templateHeader)
                    ckupIdField.set(cloned, "projects")
                    ckupTextResField.setInt(cloned, titleResId)
                    ckupChildrenField.set(cloned, children)
                    if (ckupBoolFields.isNotEmpty()) ckupBoolFields[0].setBoolean(cloned, collapsed)
                    if (ckupBoolFields.size >= 2) ckupBoolFields[1].setBoolean(cloned, false)
                    return cloned
                }
                error("Cannot instantiate SectionHeader (${ckupClass.name})")
            }

            // 1. Hook SideNav screen entry point `(ThreadsIaScreenV3Args, Composer, int)`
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
                    val inCkuy = ckvqUiStateField.get(origCkvq) ?: return@intercept chain.proceed()
                    val origCkuy = originalCkuyMap[inCkuy] ?: inCkuy

                    runCatching {
                        if (ckvgClassRef != null) {
                            for (f in ckvqAllInstanceFields) {
                                val v = f.get(origCkvq)
                                if (v != null && ckvgClassRef.isInstance(v)) {
                                    latestQuickLinkHandler = v
                                    break
                                }
                            }
                        }

                        @Suppress("UNCHECKED_CAST")
                        val topLinks = ckuyHeaderField.get(origCkuy) as? List<Any?> ?: emptyList()
                        @Suppress("UNCHECKED_CAST")
                        val bodyList = ckuyBodyField.get(origCkuy) as? List<Any?> ?: emptyList()

                        val allLinks = topLinks + bodyList
                        val anyQuickLinkTemplate = allLinks.firstOrNull { it != null && it.javaClass == ckuoClass }
                        val foundNewChat = allLinks.firstOrNull { item ->
                            if (item == null || item.javaClass != ckuoClass) return@firstOrNull false
                            val eName = ((ckuoTypeField.get(item) as? Enum<*>)?.name ?: "").uppercase(Locale.US)
                            eName == "NEW_CHAT" || (eName.contains("NEW") && eName.contains("CHAT"))
                        } ?: newChatEnum?.let { runCatching { buildQuickLink(it, anyQuickLinkTemplate) }.getOrNull() }
                        if (foundNewChat != null) {
                            latestNewChatCkuo = foundNewChat
                        }

                        if (ckurClass != null && ckurStringFields.size >= 2) {
                            @Suppress("UNCHECKED_CAST")
                            val footerList = ckuyFooterField.get(origCkuy) as? List<Any?>
                            footerList?.firstOrNull { it != null && it.javaClass == ckurClass }?.let { ckur ->
                                footerTierLabel = (ckurStringFields[0].get(ckur) as? String).orEmpty().trim()
                                footerAccountName = (ckurStringFields[1].get(ckur) as? String).orEmpty().trim()
                            }
                        }

                        val recentsHeader = bodyList.firstOrNull {
                            it != null && it.javaClass == ckupClass && ckupIdField.get(it) == "recents"
                        }
                        if (recentsHeader != null) {
                            @Suppress("UNCHECKED_CAST")
                            val recChildren = ckupChildrenField.get(recentsHeader) as? List<Any?> ?: emptyList()
                            for (child in recChildren) {
                                if (child != null && child.javaClass == ckuwClass) {
                                    val gtgl = ckuwFieldB.get(child) ?: continue
                                    val rawE = (gtglIdField.get(gtgl) as? String)?.trim().orEmpty()
                                    val title = (gtglTitleField.get(gtgl) as? String)?.trim().orEmpty()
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
                                val restoredCkvq = shallowClone(origCkvq)
                                ckvqUiStateField.set(restoredCkvq, origCkuy)
                                return@intercept chain.proceed(arrayOf(restoredCkvq, chain.getArg(1), chain.getArg(2)))
                            }
                            return@runCatching
                        }

                        val projectChildren = ArrayList<Any>()
                        projectChildren.add(buildQuickLink(newProjectEnum, foundNewChat ?: anyQuickLinkTemplate))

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

                        val anySectionTemplate = bodyList.firstOrNull { it != null && it.javaClass == ckupClass }
                        val resolvedProjectsTitleResId = resolveResId(
                            appContext,
                            "string",
                            "assistant_robin_threads_ia_section_header_superprojects",
                            "assistant_robin_threads_ia_section_header_projects",
                            "assistant_robin_side_nav_projects_title",
                            "assistant_robin_side_nav_superprojects_title",
                        ).takeIf { it != 0 }
                            ?: anySectionTemplate?.let { ckupTextResField.getInt(it) }
                            ?: 0

                        val projectsHeader = buildProjectsSectionHeader(
                            titleResId = resolvedProjectsTitleResId,
                            collapsed = projState.sectionCollapsed,
                            children = projectChildren,
                            templateHeader = anySectionTemplate,
                        )

                        val spacer = obtainSpacer(bodyList)
                        val newBody = ArrayList<Any?>()
                        var inserted = false
                        val nbIdx = bodyList.indexOfFirst {
                            it != null && it.javaClass == ckupClass && ckupIdField.get(it) == "notebooks"
                        }

                        if (nbIdx >= 0) {
                            for (idx in bodyList.indices) {
                                val item = bodyList[idx]
                                if (item != null && item.javaClass == ckupClass && ckupIdField.get(item) == "projects") {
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
                                it != null && it.javaClass == ckupClass && ckupIdField.get(it) == "recents"
                            }
                            for (idx in bodyList.indices) {
                                val item = bodyList[idx]
                                if (item != null && item.javaClass == ckupClass && ckupIdField.get(item) == "projects") {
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

                        val newCkuy = shallowClone(origCkuy)
                        if (settings.compactTopNav) {
                            val collectedFolded = ArrayList<FoldedQuickLink>()
                            val seenFolded = HashSet<String>()

                            fun shouldFoldQuickLink(item: Any?): Boolean {
                                if (item == null || item.javaClass != ckuoClass) return false
                                val eName = ((ckuoTypeField.get(item) as? Enum<*>)?.name ?: "").uppercase(Locale.US)
                                if (eName == "CUSTOMIZE") {
                                    latestCustomizeCkuo = item
                                }
                                if (eName.isEmpty() || TOP_NAV_KEEP_ENUMS.contains(eName)) return false
                                if (seenFolded.add(eName)) {
                                    collectedFolded.add(FoldedQuickLink(eName, friendlyQuickLinkLabel(eName), item))
                                }
                                return true
                            }

                            val filteredHeader = ArrayList<Any?>()
                            for (item in topLinks) {
                                if (!shouldFoldQuickLink(item)) filteredHeader.add(item)
                            }

                            val finalBody = ArrayList<Any?>()
                            var insertedTopShortcuts = false
                            var pastTopLinks = false

                            fun appendTopShortcuts() {
                                if (insertedTopShortcuts) return
                                insertedTopShortcuts = true
                                val hasCustomize = latestCustomizeCkuo != null || collectedFolded.any { it.enumName == "CUSTOMIZE" }
                                if (hasCustomize) {
                                    val connId = "gxu_nav_connectors"
                                    val connSpec = ProjectIconCatalog.specFor("extension", 12)
                                    if (isComposePainterIconHookActive) {
                                        customProjectDrawableById[connId] = connSpec.syntheticResId
                                    }
                                    val connGtak = buildGtak(connId, "Connectors", 12)
                                    finalBody.add(ckuvCtor.newInstance(false, connGtak, 7, false))
                                }
                                if (collectedFolded.isNotEmpty()) {
                                    val moreId = "gxu_nav_more"
                                    val moreSpec = ProjectIconCatalog.specFor("apps", 1)
                                    if (isComposePainterIconHookActive) {
                                        customProjectDrawableById[moreId] = moreSpec.syntheticResId
                                    }
                                    val moreGtak = buildGtak(moreId, "More", 1)
                                    finalBody.add(ckuvCtor.newInstance(false, moreGtak, 7, false))
                                }
                            }

                            for (item in newBody) {
                                if (!pastTopLinks && item != null && item.javaClass == ckuoClass) {
                                    if (!shouldFoldQuickLink(item)) {
                                        finalBody.add(item)
                                    }
                                    continue
                                }
                                if (!pastTopLinks) {
                                    pastTopLinks = true
                                    appendTopShortcuts()
                                }
                                finalBody.add(item)
                            }
                            if (!insertedTopShortcuts) appendTopShortcuts()

                            foldedQuickLinks.clear()
                            foldedQuickLinks.addAll(collectedFolded)
                            ckuyHeaderField.set(newCkuy, filteredHeader)
                            ckuyBodyField.set(newCkuy, finalBody)
                        } else {
                            ckuyBodyField.set(newCkuy, newBody)
                        }
                        originalCkuyMap[newCkuy] = origCkuy

                        val newCkvq = shallowClone(origCkvq)
                        ckvqUiStateField.set(newCkvq, newCkuy)
                        return@intercept chain.proceed(arrayOf(newCkvq, chain.getArg(1), chain.getArg(2)))
                    }.onFailure { t ->
                        xlog(Log.ERROR, "SideNav transform error: ${t.javaClass.simpleName}: ${t.message}", t)
                    }

                    chain.proceed()
                }

            // 2. Hook QuickLink click ("+ New project")
            if (ckvgInvokeRef != null) {
                runCatching {
                    module.hook(ckvgInvokeRef)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            val arg = chain.getArg(0)
                            if (arg != null && arg.javaClass == ckuoClass) {
                                val enumVal = ckuoTypeField.get(arg)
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
                    xlog(Log.WARN, "QuickLink click hook skipped: ${t.message}")
                }
            }

            // 3. Hook SideNavActionHandler: folder tap, chat tap, and conversation long-press
            val cktmClass = Class.forName(map.sideNavHandlerClass, false, cl)
            val cktmFolderTap = cktmClass.declaredMethods.first {
                it.parameterCount == 2 &&
                    it.parameterTypes[0] == gtakClass &&
                    it.parameterTypes[1] == Boolean::class.javaPrimitiveType
            }.apply { isAccessible = true }
            module.hook(cktmFolderTap)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val gtak = chain.getArg(0)
                    val id = if (gtak != null) gtakIdField.get(gtak) as? String else null
                    if (id == "gxu_nav_connectors") {
                        mainHandler.post { triggerConnectorsSettings() }
                        return@intercept null
                    }
                    if (id == "gxu_nav_more") {
                        mainHandler.post { onMoreNavClicked?.invoke() }
                        return@intercept null
                    }
                    if (id != null && id.startsWith("gxu_proj_")) {
                        val projId = id.removePrefix("gxu_proj_")
                        mainHandler.post { onProjectFolderClicked?.invoke(projId) }
                        return@intercept null
                    }
                    chain.proceed()
                }

            val cktmChatTap = cktmClass.declaredMethods.first {
                it.parameterCount == 2 &&
                    it.parameterTypes[0] == gtglClass &&
                    it.parameterTypes[1] == Boolean::class.javaPrimitiveType
            }.apply { isAccessible = true }
            module.hook(cktmChatTap)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val gtgl = chain.getArg(0)
                    val rawE = if (gtgl != null) gtglIdField.get(gtgl) as? String else null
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

            val cktmLongPress = cktmClass.declaredMethods.firstOrNull {
                it.parameterCount == 1 && it.parameterTypes[0] == gtglClass
            }?.apply { isAccessible = true }
            if (cktmLongPress != null) {
                module.hook(cktmLongPress)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val gtgl = chain.getArg(0)
                        if (gtgl != null) {
                            val rawE = (gtglIdField.get(gtgl) as? String).orEmpty()
                            val rawTitle = (gtglTitleField.get(gtgl) as? String).orEmpty()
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

            // 4. Hook section collapse ("projects") & Project folder long-press
            val cktqClass = Class.forName(map.longClickLambdaClass, false, cl)
            val cktqInvoke = cktqClass.declaredMethods.first {
                !Modifier.isStatic(it.modifiers) && it.parameterCount == 1 && !it.isBridge && !it.isSynthetic
            }.apply { isAccessible = true }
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
                            val id = if (gtak != null) gtakIdField.get(gtak) as? String else null
                            if (id != null && id.startsWith("gxu_proj_")) {
                                val projId = id.removePrefix("gxu_proj_")
                                mainHandler.post { onProjectFolderLongClicked?.invoke(projId) }
                                return@intercept hvudUnit
                            }
                        }
                    }
                    chain.proceed()
                }

            // 5. Universal Compose PainterIcon vector hook (63 custom 960x960 icons)
            if (map.iconRendererClass.isNotEmpty() && map.painterIconClass.isNotEmpty() &&
                map.resourceIconClass.isNotEmpty() && map.bitmapPainterClass.isNotEmpty() &&
                map.androidImageBitmapClass.isNotEmpty()
            ) {
                runCatching {
                    val iconRendererCls = Class.forName(map.iconRendererClass, false, cl)
                    val resourceIconCls = Class.forName(map.resourceIconClass, false, cl)
                    val painterIconCls = Class.forName(map.painterIconClass, false, cl)
                    val imgBitmapCls = Class.forName(map.androidImageBitmapClass, false, cl)
                    val bmpPainterCls = Class.forName(map.bitmapPainterClass, false, cl)

                    val resIdField = resourceIconCls.instanceFieldsOfType(Int::class.javaPrimitiveType).first()
                    val imgBmpCtor = imgBitmapCls.getDeclaredConstructor(android.graphics.Bitmap::class.java).apply {
                        isAccessible = true
                    }
                    val bmpPainterCtor = bmpPainterCls.declaredConstructors.first {
                        it.parameterCount == 2 && it.parameterTypes[1] == Long::class.javaPrimitiveType
                    }.apply { isAccessible = true }
                    val filterField = bmpPainterCls.instanceFieldsOfType(Int::class.javaPrimitiveType).firstOrNull()
                    val painterIconCtor = painterIconCls.declaredConstructors.first {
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
                        val imageBitmap = imgBmpCtor.newInstance(bmp)
                        val packedSize = (px.toLong() shl 32) or (px.toLong() and 0xFFFFFFFFL)
                        val bitmapPainter = bmpPainterCtor.newInstance(imageBitmap, packedSize)
                        runCatching { filterField?.setInt(bitmapPainter, 2) }
                        val painterIcon = painterIconCtor.newInstance(bitmapPainter, null, true)
                        composePainterIconCache[syntheticResId] = painterIcon
                        return painterIcon
                    }

                    val renderMethod = iconRendererCls.declaredMethods.first { m ->
                        m.name == map.iconRendererMethod && m.parameterCount == 7
                    }.apply { isAccessible = true }
                    module.hook(renderMethod)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            val iconArg = chain.getArg(0)
                            if (iconArg != null && iconArg.javaClass == resourceIconCls) {
                                val resId = runCatching { resIdField.getInt(iconArg) }.getOrDefault(0)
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
                    xlog(Log.INFO, "Installed ${iconRendererCls.name}.${renderMethod.name} PainterIcon vector hook (63 icons)")
                }.onFailure { t ->
                    isComposePainterIconHookActive = false
                    xlog(Log.WARN, "PainterIcon hook skipped, falling back to host folder drawable: ${t.message}")
                }
            }

            if (map.folderRowLambdaClass.isNotEmpty()) {
                runCatching {
                    val clbuClass = Class.forName(map.folderRowLambdaClass, false, cl)
                    val clbuCtor = clbuClass.declaredConstructors.first { ctor ->
                        ctor.parameterCount >= 5 &&
                            ctor.parameterTypes[1] == ckuvClass &&
                            ctor.parameterTypes[2] == Int::class.javaPrimitiveType
                    }.apply { isAccessible = true }
                    val clbuIconResField = clbuClass.declaredFields.first {
                        !Modifier.isStatic(it.modifiers) &&
                            it.type == Int::class.javaPrimitiveType &&
                            it.name != "\$cid"
                    }.apply { isAccessible = true }
                    module.hook(clbuCtor)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            val res = chain.proceed()
                            runCatching {
                                val thisObj = chain.thisObject ?: return@runCatching
                                val ckuvArg = chain.getArg(1) ?: return@runCatching
                                val gtak = ckuvFieldB.get(ckuvArg) ?: return@runCatching
                                val gtakId = gtakIdField.get(gtak) as? String ?: return@runCatching
                                val customId = customProjectDrawableById[gtakId]
                                if (customId != null && customId != 0) {
                                    clbuIconResField.setInt(thisObj, customId)
                                }
                            }
                            res
                        }
                    xlog(Log.INFO, "Installed ${clbuClass.name} native icon ID override hook")
                }.onFailure { t ->
                    xlog(Log.WARN, "Folder row icon override hook skipped: ${t.message}")
                }
            }

            sideNavInstalled.set(true)
            isSideNavHookActive = true
            xlog(Log.INFO, "Installed native Compose SideNav Projects hooks successfully (${ckwyClass.name}.${gMethod.name})")
        }.onFailure { t ->
            xlog(Log.ERROR, "Native SideNav hook error (${t.javaClass.simpleName}: ${t.message})", t)
        }
    }

    private fun installCustomizeConnectorsTabHook(module: XposedModule, cl: ClassLoader) {
        runCatching {
            val vmClass = Class.forName(CUSTOMIZE_VM_CLASS, false, cl)
            val ctor = vmClass.declaredConstructors.firstOrNull() ?: return
            ctor.isAccessible = true
            module.hook(ctor)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val res = chain.proceed()
                    val reqAt = pendingOpenConnectorsTabAtMs
                    if (reqAt > 0L && System.currentTimeMillis() - reqAt <= 6000L) {
                        pendingOpenConnectorsTabAtMs = 0L
                        val vm = chain.thisObject
                        if (vm != null) {
                            runCatching { switchCustomizeVmToConnectorsTab(vm) }
                                .onFailure { t -> xlog(Log.WARN, "switchCustomizeVmToConnectorsTab failed: ${t.message}") }
                        }
                    }
                    res
                }
            customizeConnectorsInstalled.set(true)
            xlog(Log.INFO, "Installed CustomizeViewModel Connectors-tab hook")
        }.onFailure { t ->
            xlog(Log.WARN, "CustomizeViewModel Connectors-tab hook skipped: ${t.message}")
        }
    }

    private fun switchCustomizeVmToConnectorsTab(vm: Any) {
        val fields = vm.javaClass.declaredFields
            .filter { !Modifier.isStatic(it.modifiers) }
            .onEach { it.isAccessible = true }

        // 1. Find the tab enum (e.g. bqhv with APPS / DISCOVER / SKILLS)
        val tabEnumField = fields.firstOrNull { f ->
            f.type.isEnum && f.type.enumConstants?.any { (it as? Enum<*>)?.name == "APPS" } == true
        } ?: return
        val tabEnumClass = tabEnumField.type
        val appsEnum = tabEnumClass.enumConstants?.firstOrNull { (it as? Enum<*>)?.name == "APPS" } ?: return

        // Update initial tab field (`s`)
        runCatching { tabEnumField.set(vm, appsEnum) }

        // 2. Find the MutableStateFlow field (`k`) holding a value object with a field of tabEnumClass (e.g. bqja)
        for (f in fields) {
            val flow = f.get(vm) ?: continue
            val getter = flow.javaClass.methods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.parameterCount == 0 &&
                    m.returnType == Any::class.java &&
                    m.name != "toString" && m.name != "clone"
            } ?: continue
            val curVal = runCatching { getter.invoke(flow) }.getOrNull() ?: continue
            val innerTabField = curVal.javaClass.declaredFields.firstOrNull {
                !Modifier.isStatic(it.modifiers) && it.type == tabEnumClass
            } ?: continue
            innerTabField.isAccessible = true
            val cloned = shallowClone(curVal)
            innerTabField.set(cloned, appsEnum)
            val setter = flow.javaClass.methods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.parameterCount == 1 &&
                    m.parameterTypes[0] == Any::class.java &&
                    (m.returnType == Void.TYPE || m.returnType == Boolean::class.javaPrimitiveType)
            } ?: continue
            setter.invoke(flow, cloned)
            xlog(Log.INFO, "Switched CustomizeViewModel to APPS (Connectors) tab via ${f.name}.${setter.name}")
            return
        }
    }

    private fun installComposeThreadMenuHooks(module: XposedModule, cl: ClassLoader, map: RobinHookMap) {
        if (map.composeThreadMenuClass.isEmpty() || map.composeThreadMenuMethod.isEmpty() ||
            map.threadActionItemClass.isEmpty() || map.threadActionEnumClass.isEmpty()
        ) {
            return
        }
        runCatching {
            val clcaClass = Class.forName(map.composeThreadMenuClass, false, cl)
            val ckuwClass = Class.forName(map.threadItemClass, false, cl)
            val ckphClass = Class.forName(map.threadActionItemClass, false, cl)
            val ckpgClass = Class.forName(map.threadActionEnumClass, false, cl)
            val hvudClass = Class.forName(map.kotlinUnitClass, false, cl)
            val hvudUnit = hvudClass.declaredFields.first {
                Modifier.isStatic(it.modifiers) && it.type == hvudClass
            }.apply { isAccessible = true }.get(null)

            val ckuwCtor = ckuwClass.declaredConstructors.first {
                it.parameterCount == 6 && it.parameterTypes[0] == Boolean::class.javaPrimitiveType
            }
            val gtglClass = ckuwCtor.parameterTypes[1]
            val ckuwFieldB = ckuwClass.instanceFieldsOfType(gtglClass).first()
            val gtglStrFields = gtglClass.instanceFieldsOfType(String::class.java)
            val gtglIdField = gtglStrFields[0]
            val gtglTitleField = gtglStrFields[1]

            val ckpgMove = ckpgClass.enumConstants?.firstOrNull { (it as? Enum<*>)?.name == "MOVE_TO_PROJECT" }
                ?: error("MOVE_TO_PROJECT missing on ${ckpgClass.name}")
            val ckpgRemove = ckpgClass.enumConstants?.firstOrNull { (it as? Enum<*>)?.name == "REMOVE_FROM_PROJECT" }
                ?: error("REMOVE_FROM_PROJECT missing on ${ckpgClass.name}")
            val ckphActionField = ckphClass.instanceFieldsOfType(ckpgClass).first()
            val ckphCtor = ckphClass.declaredConstructors.first { it.parameterCount == 4 }.apply {
                isAccessible = true
            }

            val clcaMethodS = clcaClass.declaredMethods.first { m ->
                m.name == map.composeThreadMenuMethod &&
                    m.parameterCount >= 6 &&
                    m.parameterTypes[0] == List::class.java &&
                    m.parameterTypes[1] == Boolean::class.javaPrimitiveType
            }.apply { isAccessible = true }
            val paramCount = clcaMethodS.parameterCount

            fun extractGtglFromCallbackLambda(fnObj: Any?): Any? {
                if (fnObj == null) return null
                val fields = instanceFieldsCache.getOrPut(fnObj.javaClass) {
                    fnObj.javaClass.declaredFields
                        .filter { !Modifier.isStatic(it.modifiers) && !it.type.isPrimitive }
                        .onEach { it.isAccessible = true }
                        .toTypedArray()
                }
                for (f in fields) {
                    val v = runCatching { f.get(fnObj) }.getOrNull() ?: continue
                    if (gtglClass.isInstance(v)) return v
                    if (ckuwClass.isInstance(v)) return ckuwFieldB.get(v)
                }
                return null
            }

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
                            val gtgl = extractGtglFromCallbackLambda(chain.getArg(3))
                            val rawE = if (gtgl != null) (gtglIdField.get(gtgl) as? String).orEmpty() else ""
                            val rawTitle = if (gtgl != null) (gtglTitleField.get(gtgl) as? String).orEmpty() else ""
                            val realId = if (rawE.startsWith("gxu_item::")) {
                                rawE.split("::").getOrNull(2).orEmpty()
                            } else {
                                rawE
                            }
                            val cleanTitle = rawTitle.trimStart('\u00A0', ' ').trim()

                            val hCtx = appContext
                            val addToProjectTextRes = resolveResId(
                                hCtx,
                                "string",
                                "assistant_chat_threads_chat_add_to_project_menu_description",
                            )
                            val addToProjectIconRes = resolveResId(
                                hCtx,
                                "drawable",
                                "assistant_lumi_icons_folder_open_24",
                                "assistant_lumi_icons_folder_24",
                            )
                            val removeFromProjectTextRes = resolveResId(
                                hCtx,
                                "string",
                                "assistant_chat_threads_chat_remove_from_superproject_menu_description",
                                "assistant_chat_threads_chat_remove_from_project_menu_description",
                            )
                            val removeFromProjectIconRes = resolveResId(
                                hCtx,
                                "drawable",
                                "assistant_lumi_icons_undo_24",
                            )
                            if (addToProjectTextRes == 0) return@runCatching null

                            val newList = ArrayList<Any?>(origList)
                            val moveItem = ckphCtor.newInstance(
                                ckpgMove,
                                addToProjectTextRes,
                                if (addToProjectIconRes != 0) Integer.valueOf(addToProjectIconRes) else null,
                                299035,
                            )
                            val existingMoveIdx = newList.indexOfFirst { it != null && ckphActionField.get(it) === ckpgMove }
                            if (existingMoveIdx >= 0) {
                                newList[existingMoveIdx] = moveItem
                            } else {
                                val deleteIdx = newList.indexOfLast {
                                    val act = if (it != null) ckphActionField.get(it) else null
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
                            val existingRemoveIdx = newList.indexOfFirst { it != null && ckphActionField.get(it) === ckpgRemove }
                            if (assigned != null && removeFromProjectTextRes != 0) {
                                val removeItem = ckphCtor.newInstance(
                                    ckpgRemove,
                                    removeFromProjectTextRes,
                                    if (removeFromProjectIconRes != 0) Integer.valueOf(removeFromProjectIconRes) else null,
                                    300085,
                                )
                                if (existingRemoveIdx >= 0) {
                                    newList[existingRemoveIdx] = removeItem
                                } else {
                                    val moveIdx = newList.indexOfFirst { it != null && ckphActionField.get(it) === ckpgMove }
                                    newList.add((moveIdx + 1).coerceIn(0, newList.size), removeItem)
                                }
                            } else if (existingRemoveIdx >= 0 && pair.first.replaceNotebooks) {
                                newList.removeAt(existingRemoveIdx)
                            }
                            newList
                        }.onFailure { t ->
                            xlog(Log.WARN, "Compose thread menu transform error: ${t.message}")
                        }.getOrNull()

                        if (transformedList != null) {
                            val newArgs = Array(paramCount) { idx -> if (idx == 0) transformedList else chain.getArg(idx) }
                            return@intercept chain.proceed(newArgs)
                        }
                    }
                    chain.proceed()
                }

            if (map.composeMenuActionHandlerClass.isNotEmpty()) {
                val ckvkClass = Class.forName(map.composeMenuActionHandlerClass, false, cl)
                val ckvkInvoke = ckvkClass.declaredMethods.first {
                    it.name == "invoke" && it.parameterCount == 2
                }.apply { isAccessible = true }
                module.hook(ckvkInvoke)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val ckpgArg = chain.getArg(0)
                        val gtglArg = chain.getArg(1)
                        if (ckpgArg != null && gtglArg != null &&
                            ckpgClass.isInstance(ckpgArg) && gtglClass.isInstance(gtglArg)
                        ) {
                            val pair = ensureFreshCache()
                            val projectsActive = pair?.first?.enabled == true && pair.first.projectsEnabled
                            val rawE = (gtglIdField.get(gtglArg) as? String).orEmpty()
                            val rawTitle = (gtglTitleField.get(gtglArg) as? String).orEmpty()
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
                            if (rawE.startsWith("gxu_item::")) {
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
            }

            composeMenuInstalled.set(true)
            xlog(Log.INFO, "Installed native Compose thread menu hooks (${clcaClass.name}.${clcaMethodS.name})")
        }.onFailure { t ->
            xlog(Log.WARN, "Compose thread menu hook skipped: ${t.message}")
        }
    }

    private fun installThreadSheetHooks(module: XposedModule, cl: ClassLoader, map: RobinHookMap) {
        if (map.threadSheetFragClass.isEmpty()) return
        runCatching {
            val ckppClass = Class.forName(map.threadSheetFragClass, false, cl)
            val ckuwClass = Class.forName(map.threadItemClass, false, cl)
            val gtglClass = ckuwClass.declaredConstructors.first {
                it.parameterCount == 6 && it.parameterTypes[0] == Boolean::class.javaPrimitiveType
            }.parameterTypes[1]

            val peerGetter = ckppClass.declaredMethods.first { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.parameterCount == 0 &&
                    !m.returnType.isPrimitive &&
                    m.returnType != Any::class.java &&
                    m.returnType != Class::class.java &&
                    m.returnType.declaredMethods.any { pm ->
                        pm.returnType.name.endsWith("ThreadsActionsBottomSheetViewModel")
                    }
            }.apply { isAccessible = true }
            val ckpwClass = peerGetter.returnType
            val ckppDismiss = ckppClass.getMethod("dismissAllowingStateLoss")
            val ckpwFragField = ckpwClass.instanceFieldsOfType(ckppClass).first()
            val ckpwConvField = ckpwClass.instanceFieldsOfType(gtglClass).first()
            val gtglStrFields = gtglClass.instanceFieldsOfType(String::class.java)
            val gtglIdField = gtglStrFields[0]
            val gtglTitleField = gtglStrFields[1]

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
                    runCatching { drawableSetter.invoke(btn, dr) }
                }
            }

            fun applyProjectActionsToSheet(frag: Any, ckpw: Any, rootView: View) {
                val pair = ensureFreshCache() ?: return
                if (!pair.first.enabled || !pair.first.projectsEnabled) return

                val gtgl = ckpwConvField.get(ckpw)
                val rawE = if (gtgl != null) (gtglIdField.get(gtgl) as? String).orEmpty() else ""
                val rawTitle = if (gtgl != null) (gtglTitleField.get(gtgl) as? String).orEmpty() else ""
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
                val moveBtnId = resolveResId(
                    ctx,
                    "id",
                    "assistant_robin_threads_actions_thread_to_project_button",
                    "assistant_robin_threads_actions_move_to_project_button",
                )
                val removeBtnId = resolveResId(
                    ctx,
                    "id",
                    "assistant_robin_threads_actions_remove_thread_from_project_button",
                    "assistant_robin_threads_actions_remove_from_project_button",
                )
                val folderIconRes = resolveResId(
                    ctx,
                    "drawable",
                    "assistant_lumi_icons_folder_open_24",
                    "assistant_lumi_icons_folder_24",
                )
                val removeIconRes = resolveResId(
                    ctx,
                    "drawable",
                    "assistant_lumi_icons_undo_24",
                )

                val assigned = pair.second.findProjectForChat(rawId, title)

                if (moveBtnId != 0) {
                    rootView.findViewById<android.widget.Button>(moveBtnId)?.let { moveBtn ->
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
                }

                if (removeBtnId != 0) {
                    rootView.findViewById<android.widget.Button>(removeBtnId)?.let { removeBtn ->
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
                        } else if (pair.first.replaceNotebooks) {
                            removeBtn.visibility = View.GONE
                        }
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
                    val ckpw = runCatching { peerGetter.invoke(frag) }.getOrNull() ?: return@intercept res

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

            if (map.threadSheetCollectorClass.isNotEmpty()) {
                runCatching {
                    val ckpsClass = Class.forName(map.threadSheetCollectorClass, false, cl)
                    val ckpwFieldInCkps = ckpsClass.instanceFieldsOfType(ckpwClass).firstOrNull()
                    val viewFieldInCkps = ckpsClass.declaredFields.firstOrNull {
                        !Modifier.isStatic(it.modifiers) && View::class.java.isAssignableFrom(it.type)
                    }?.apply { isAccessible = true }
                    val ckpsMethods = ckpsClass.declaredMethods.filter { m ->
                        !Modifier.isStatic(m.modifiers) && m.parameterCount == 1 && !m.isBridge && !m.isSynthetic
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
                                    val frag = ckpwFragField.get(ckpw) ?: return@runCatching
                                    applyProjectActionsToSheet(frag, ckpw, rootView)
                                }.onFailure { e ->
                                    xlog(Log.WARN, "Sheet state collector post-apply error: ${e.message}")
                                }
                                res
                            }
                    }
                    xlog(Log.INFO, "Installed ${ckpsClass.name} async state collector hook (${ckpsMethods.size} methods)")
                }.onFailure { t ->
                    xlog(Log.WARN, "Sheet state collector hook skipped: ${t.message}")
                }
            }

            threadSheetInstalled.set(true)
            xlog(Log.INFO, "Installed native thread bottom-sheet 'Add to project / Remove' hooks (${ckppClass.name})")
        }.onFailure { t ->
            xlog(Log.WARN, "Thread sheet hook skipped: ${t.message}")
        }
    }

    private fun installAutoHighHooks(module: XposedModule, cl: ClassLoader, map: RobinHookMap) {
        if (map.autoHighCoroutineClass.isEmpty() || map.modeSelectorDataClass.isEmpty() ||
            map.thinkingUiModelClass.isEmpty() || map.thinkingOptionClass.isEmpty() ||
            map.thinkingSelectCoroutineClass.isEmpty() || map.coroutinesLaunchClass.isEmpty()
        ) {
            return
        }
        runCatching {
            val bdnpClass = Class.forName(map.autoHighCoroutineClass, false, cl)
            val bdnmClass = Class.forName(map.modeSelectorDataClass, false, cl)
            val bdsuClass = Class.forName(map.thinkingUiModelClass, false, cl)
            val bdstClass = Class.forName(map.thinkingOptionClass, false, cl)
            val bdntClass = Class.forName(map.thinkingSelectCoroutineClass, false, cl)
            val launchCls = Class.forName(map.coroutinesLaunchClass, false, cl)
            val modeVmClass = Class.forName(MODE_SELECTOR_VM_CLASS, false, cl)

            val bdnpVmField = bdnpClass.instanceFieldsOfType(modeVmClass).first()
            val bdnpSurfaceField = bdnpClass.declaredFields.firstOrNull {
                !Modifier.isStatic(it.modifiers) && it.type.isEnum
            }?.apply { isAccessible = true }

            val modeVmChatCtrlField = modeVmClass.declaredFields.firstOrNull {
                !Modifier.isStatic(it.modifiers) && it.type.name.endsWith("ChatControllerId")
            }?.apply { isAccessible = true }
            val vmCtor = modeVmClass.declaredConstructors.maxByOrNull { it.parameterCount }!!
            val modeVmScopeField = modeVmClass.instanceFieldsOfType(vmCtor.parameterTypes[1]).first()
            val modeVmDispatcherField = modeVmClass.instanceFieldsOfType(vmCtor.parameterTypes[2]).first()

            val bdnmThinkingField = bdnmClass.instanceFieldsOfType(bdsuClass).first()
            val bdnmVisibleField = bdnmClass.instanceFieldsOfType(Boolean::class.javaPrimitiveType).first()
            val bdnmConfigField = bdnmClass.declaredFields.firstOrNull { f ->
                !Modifier.isStatic(f.modifiers) &&
                    f.type != bdsuClass &&
                    bdnpClass.declaredFields.any { !Modifier.isStatic(it.modifiers) && it.type == f.type }
            }?.apply { isAccessible = true }

            val bdsuSelectedField = bdsuClass.instanceFieldsOfType(bdstClass).first()
            val bdsuOptionsField = bdsuClass.instanceFieldsOfType(List::class.java).first()

            val bdstIdField = bdstClass.instanceFieldsOfType(Int::class.javaPrimitiveType).first()
            val bdstStrFields = bdstClass.instanceFieldsOfType(String::class.java)
            val bdstRoutingField = bdstStrFields[0]
            val bdstTitleField = bdstStrFields[1]
            val bdstBoolFields = bdstClass.instanceFieldsOfType(Boolean::class.javaPrimitiveType)
            val bdstDisabledField = bdstBoolFields[1]

            val bdntCtor: Constructor<*> = bdntClass.declaredConstructors.first {
                it.parameterCount == 4 &&
                    it.parameterTypes[0] == modeVmClass &&
                    it.parameterTypes[1] == String::class.java &&
                    it.parameterTypes[2] == Int::class.javaPrimitiveType
            }.apply { isAccessible = true }

            val launchMethod: Method = launchCls.declaredMethods.first { m ->
                Modifier.isStatic(m.modifiers) &&
                    m.name == map.coroutinesLaunchMethod &&
                    m.parameterCount == 5 &&
                    m.parameterTypes[0] == modeVmScopeField.type &&
                    m.parameterTypes[1] == modeVmDispatcherField.type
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
                        if (!bdnmVisibleField.getBoolean(bdnm)) return@runCatching

                        val thisBdnp = chain.thisObject ?: return@runCatching
                        val surfaceObj = bdnpSurfaceField?.get(thisBdnp)
                        val surfaceStr = ((surfaceObj as? Enum<*>)?.name ?: surfaceObj?.toString()).orEmpty()
                        // Check surface enum directly in memory; NEVER invoke UI AccessibilityNodeProvider
                        // from ModeSelectorViewModel's coroutine thread (causes semantics/IME churn).
                        if (surfaceStr.contains("TASK", ignoreCase = true) ||
                            surfaceStr.contains("AGENT", ignoreCase = true)
                        ) {
                            return@runCatching
                        }

                        val bdsu = bdnmThinkingField.get(bdnm) ?: return@runCatching
                        @Suppress("UNCHECKED_CAST")
                        val options = bdsuOptionsField.get(bdsu) as? List<Any?> ?: return@runCatching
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
                            val disabled = bdstDisabledField.getBoolean(opt)
                            val title = (bdstTitleField.get(opt) as? String)?.trim().orEmpty()
                            !disabled && matchesTarget(title)
                        } ?: return@runCatching

                        val selectedOpt = bdsuSelectedField.get(bdsu)
                        val curId = if (selectedOpt != null) bdstIdField.getInt(selectedOpt) else -1
                        val curTitle = if (selectedOpt != null) (bdstTitleField.get(selectedOpt) as? String)?.trim().orEmpty() else ""
                        val targetId = bdstIdField.getInt(targetOpt)
                        val routingVariantId = (bdstRoutingField.get(targetOpt) as? String).orEmpty()

                        val modeVm = bdnpVmField.get(thisBdnp) ?: return@runCatching
                        val chatCtrl = modeVmChatCtrlField?.get(modeVm)?.toString().orEmpty()
                        // Scope strictly once per (ModeSelectorViewModel, ChatControllerId, targetLevel)
                        // without modeCfgHash so composer/input state changes never re-trigger model switching mid-typing!
                        val scopeKey = "${System.identityHashCode(modeVm)}::$chatCtrl::$targetLevel"

                        if (curId == targetId || matchesTarget(curTitle)) {
                            autoHighSwitchedScopes.add(scopeKey)
                            return@runCatching
                        }

                        if (autoHighSwitchedScopes.add(scopeKey)) {
                            mainHandler.post {
                                runCatching {
                                    val scope = modeVmScopeField.get(modeVm)
                                    val dispatcher = modeVmDispatcherField.get(modeVm)
                                    val block = bdntCtor.newInstance(modeVm, routingVariantId, targetId, null)
                                    launchMethod.invoke(null, scope, dispatcher, 0, block, 2)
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
            xlog(Log.INFO, "Installed silent native ModeSelectorViewModel Auto High hook (${bdnpClass.name} -> ${bdntClass.name})")
        }.onFailure { t ->
            xlog(Log.WARN, "Native Auto High hook unavailable: ${t.message}")
        }
    }

    private fun installQuotaHooks(module: XposedModule, cl: ClassLoader, map: RobinHookMap) {
        if (map.quotaSuccessClass.isEmpty() || map.usageLimitsDataClass.isEmpty() || map.gxuUsageClass.isEmpty()) {
            return
        }
        runCatching {
            val clfqClass = Class.forName(map.quotaSuccessClass, false, cl)
            val clggClass = Class.forName(map.usageLimitsDataClass, false, cl)
            val clgcClass = Class.forName(map.gxuUsageClass, false, cl)

            val clfqCtor = clfqClass.declaredConstructors.first {
                it.parameterCount == 3 && it.parameterTypes[0] == clggClass
            }.apply { isAccessible = true }
            val clfqDataField = clfqClass.instanceFieldsOfType(clggClass).first()

            val clggTierField = clggClass.instanceFieldsOfType(String::class.java).first()
            val clggListField = clggClass.instanceFieldsOfType(List::class.java).first()

            val clgcPctField = clgcClass.instanceFieldsOfType(Float::class.javaPrimitiveType).first()
            val clgcStrFields = clgcClass.instanceFieldsOfType(String::class.java)
            val clgcResetLabelField = clgcStrFields[1]
            val clgcPoolEnumField = clgcClass.declaredFields.first {
                !Modifier.isStatic(it.modifiers) && it.type.isEnum
            }.apply { isAccessible = true }
            val clgcInstantField = clgcClass.declaredFields.firstOrNull {
                !Modifier.isStatic(it.modifiers) && it.type.name.contains("Instant")
            }?.apply { isAccessible = true }

            module.hook(clfqCtor)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val res = chain.proceed()
                    runCatching {
                        val clfq = chain.thisObject ?: return@runCatching
                        val clgg = clfqDataField.get(clfq) ?: return@runCatching
                        val tier = (clggTierField.get(clgg) as? String).orEmpty().trim()
                        @Suppress("UNCHECKED_CAST")
                        val gxuList = clggListField.get(clgg) as? List<Any?> ?: return@runCatching

                        var fiveHour: QuotaWindow? = null
                        var weekly: QuotaWindow? = null

                        for (item in gxuList.filterNotNull()) {
                            if (item.javaClass != clgcClass) continue
                            val rawPct = clgcPctField.getFloat(item)
                            val usedPct = (if (rawPct <= 1.001f) rawPct * 100f else rawPct)
                                .roundToInt()
                                .coerceIn(0, 100)
                            val resetLabel = (clgcResetLabelField.get(item) as? String)?.trim()?.takeIf { it.isNotEmpty() }
                            val poolEnum = clgcPoolEnumField.get(item)
                            val poolName = ((poolEnum as? Enum<*>)?.name ?: poolEnum?.toString()).orEmpty()
                            val instantObj = clgcInstantField?.get(item)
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
                        xlog(Log.WARN, "Quota capture error: ${e.message}")
                    }
                    res
                }

            if (map.hiltVmMapClass.isNotEmpty() && map.hiltVmMapMethod.isNotEmpty()) {
                runCatching {
                    val xtyClass = Class.forName(map.hiltVmMapClass, false, cl)
                    val mapMethod = xtyClass.declaredMethods.first { m ->
                        m.name == map.hiltVmMapMethod && m.parameterCount == 0
                    }.apply { isAccessible = true }
                    module.hook(mapMethod)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            val mapRes = chain.proceed()
                            runCatching {
                                val vmMap = mapRes as? Map<*, *> ?: return@runCatching
                                val provider = vmMap[USAGE_LIMITS_VM_CLASS] ?: return@runCatching
                                val isNewProvider = latestUsageLimitsProvider !== provider
                                latestUsageLimitsProvider = provider
                                if (isNewProvider) {
                                    val shouldSchedule = System.currentTimeMillis() - lastQuotaRefreshAtMs > 45_000L
                                    if (shouldSchedule) {
                                        xlog(Log.INFO, "Captured Hilt UsageLimitsViewModel provider from ${xtyClass.name}.${mapMethod.name}()")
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
                    xlog(Log.INFO, "Installed Hilt ViewModelCImpl (${xtyClass.name}.${mapMethod.name}) provider hook")
                }.onFailure { t ->
                    xlog(Log.WARN, "Hilt provider hook skipped: ${t.message}")
                }
            }

            quotaInstalled.set(true)
            isQuotaHookActive = true
            xlog(Log.INFO, "Installed native UsageLimitsViewModel (${clfqClass.name}) quota hook")
        }.onFailure { t ->
            xlog(Log.WARN, "Native quota hook unavailable: ${t.message}")
        }
    }
}
