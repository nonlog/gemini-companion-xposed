package dev.nonlog.geminicompanion.xposed

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Selection
import android.text.TextWatcher
import android.util.Log
import android.view.View
import android.widget.EditText
import java.lang.ref.WeakReference
import dev.nonlog.geminicompanion.model.CompanionSettings
import dev.nonlog.geminicompanion.model.ProjectChatItem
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
    private const val INPUT_MENTIONS_VM_CLASS =
        "com.google.android.apps.search.assistant.surfaces.voice.robin.ui.mentions.InputMentionsViewModel"
    private const val TAGGED_INPUT_MENTION_CLASS =
        "com.google.android.apps.search.assistant.surfaces.voice.robin.ui.mentions.TaggedInputMention"
    private const val TAG_SYMBOL_CLASS =
        "com.google.android.apps.search.assistant.surfaces.voice.robin.ui.mentions.TagSymbol"
    private const val MENTION_ATTACHMENT_TYPE_CLASS =
        "com.google.android.apps.search.assistant.surfaces.voice.robin.ui.mentions.MentionAttachmentType"
    private const val MENTION_SURFACE_CLASS =
        "com.google.android.apps.search.assistant.surfaces.voice.robin.ui.mentions.MentionSurface"

    data class NativeMentionInsertResult(
        val inserted: List<String>,
        val skipped: List<String>,
        val missing: List<String>,
        val availableCount: Int,
        val error: String? = null,
    )

    private class MentionNativeBridge(
        val coordClass: Class<*>,
        val selectMethod: Method,
        val getVmMethod: Method,
        val controllerField: Field,
        val controllerGetMentionsMethod: Method,
        val mentionDataClass: Class<*>,
        val mentionDataStrFields: List<Field>,
        val mentionDataListFields: List<Field>,
        val mentionDataObjFields: List<Field>,
        val rawMentionsDataClass: Class<*>,
        val rawMentionsListFields: List<Field>,
        val mentionsLoadedClass: Class<*>,
        val loadedRawDataField: Field,
        val mentionsCacheClass: Class<*>?,
        val vmCacheField: Field?,
        val cacheRefreshMethod: Method?,
        val attachmentTypeClass: Class<*>,
        val taggedMentionClass: Class<*>,
        val taggedMentionStrFields: List<Field>,
        val tagSymbolClass: Class<*>,
        val tagSymbolAt: Any,
    )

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
        val isRunning: Boolean = false,
        val nativeThreadItem: Any? = null,
        val recencyRank: Int = Int.MAX_VALUE,
    )

    private data class SyntheticChatTarget(
        val projectId: String,
        val normConvId: String,
        val title: String,
        val matchedGtgl: Any?,
    )

    private data class PendingDeleteCandidate(
        val normConvId: String,
        val rawThreadId: String,
        val title: String,
        val requestedAtMs: Long,
    )

    private data class PendingNewChatTarget(
        val projectId: String,
        val projectName: String,
        val fromConvId: String,
        val existingConvIds: Set<String>,
        val armedAtMs: Long,
    )

    @Volatile
    private var pendingDeleteCandidate: PendingDeleteCandidate? = null

    @Volatile
    private var pendingNewChatTarget: PendingNewChatTarget? = null

    @Volatile
    private var lastSeenRecentsOrderedIds: List<String> = emptyList()

    private val recentlyPrunedAtMs = ConcurrentHashMap<String, Long>()

    private val sideNavInstalled = AtomicBoolean(false)
    private val composeMenuInstalled = AtomicBoolean(false)
    private val threadSheetInstalled = AtomicBoolean(false)
    private val autoHighInstalled = AtomicBoolean(false)
    private val quotaInstalled = AtomicBoolean(false)
    private val customizeConnectorsInstalled = AtomicBoolean(false)
    private val mentionsInstalled = AtomicBoolean(false)
    private val dialogRenameInstalled = AtomicBoolean(false)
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
    var isMentionsHookActive: Boolean = false
        private set

    @Volatile
    private var mentionBridge: MentionNativeBridge? = null

    @Volatile
    private var latestMentionCoordinatorRef: WeakReference<Any>? = null

    @Volatile
    private var latestMentionEditTextRef: WeakReference<EditText>? = null

    private val mentionCoordinatorRefs: MutableList<WeakReference<Any>> =
        Collections.synchronizedList(ArrayList())

    @Volatile
    private var cachedMentionItems: List<Any> = emptyList()

    @Volatile
    private var cachedMentionItemsAtMs: Long = 0L

    @Volatile
    private var cachedMentionAccount: String = ""

    @Volatile
    var activeHookSummary: String = ""
        private set

    @Volatile
    var footerAccountName: String = ""
        private set

    @Volatile
    var footerAccountEmail: String = ""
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
    private val internalModelSwitchInFlight = AtomicBoolean(false)
    @Volatile
    private var lastRestoredModelConvId: String = ""
    @Volatile
    private var lastKnownModelId: Int = -1
    @Volatile
    private var lastKnownVariantId: String = ""
    @Volatile
    private var lastModeSelectorVmRef: java.lang.ref.WeakReference<Any>? = null
    @Volatile
    private var convModelRestoreInvoker: ((Any, Int, String) -> Unit)? = null

    private fun onActiveConversationSwitched(prevId: String, newId: String) {
        val ctx = appContext ?: return
        if (prevId.isNotBlank() && prevId != newId && lastKnownModelId > 0) {
            if (CompanionBridge.getSavedConvModel(ctx, prevId) == null) {
                CompanionBridge.saveConvModel(ctx, prevId, lastKnownModelId, lastKnownVariantId)
                xlog(Log.INFO, "NativeConvModel: snapshotted prev conv=$prevId -> modeId=$lastKnownModelId variant='$lastKnownVariantId'")
            }
        }
        if (newId.isNotBlank() && newId != prevId) {
            lastRestoredModelConvId = ""
            mainHandler.postDelayed({ triggerConvModelRestore(newId) }, 150L)
        }
    }

    private fun triggerConvModelRestore(convId: String, explicitVm: Any? = null): Boolean {
        if (convId.isBlank() || lastRestoredModelConvId == convId) return false
        val ctx = appContext ?: return false
        val settings = ensureFreshCache()?.first
        if (settings != null && !settings.enabled) return false
        val saved = CompanionBridge.getSavedConvModel(ctx, convId)
        val vm = explicitVm ?: lastModeSelectorVmRef?.get()
        val invoker = convModelRestoreInvoker
        if (saved == null) {
            lastRestoredModelConvId = convId
            return false
        }
        if (vm == null || invoker == null) return false
        val (savedModeId, savedVariantId) = saved
        val curId = lastKnownModelId
        val curVar = lastKnownVariantId
        lastRestoredModelConvId = convId
        if (savedModeId == curId && savedVariantId == curVar) return false
        mainHandler.post {
            internalModelSwitchInFlight.set(true)
            try {
                invoker.invoke(vm, savedModeId, savedVariantId)
                lastKnownModelId = savedModeId
                lastKnownVariantId = savedVariantId
                xlog(Log.INFO, "NativeConvModel: restored conv=$convId -> modeId=$savedModeId variant='$savedVariantId' (was modeId=$curId variant='$curVar')")
            } catch (e: Throwable) {
                xlog(Log.WARN, "NativeConvModel restore failed: ${e.message}")
            } finally {
                mainHandler.postDelayed({ internalModelSwitchInFlight.set(false) }, 300L)
            }
        }
        return true
    }
    private val originalCkuyMap: MutableMap<Any, Any> = Collections.synchronizedMap(WeakHashMap())
    private val usageLimitsVmByActivity: MutableMap<Activity, Any> = Collections.synchronizedMap(WeakHashMap())
    private val hookedSectionToggleClasses: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val listItemTitleFieldCache = ConcurrentHashMap<Class<*>, Field>()
    private val paddedChatModifiers: MutableSet<Any> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<Any, Boolean>()))

    @Volatile
    private var highlightedProjectLabels: Set<String> = emptySet()

    private const val PROJECT_CHAT_INDENT = "\u00A0\u00A0\u00A0\u00A0\u00A0\u00A0"
    private const val PROJECT_CHAT_MARKER = "\u200B"
    private const val PROJECT_CHAT_START_PADDING_DP = 24.0f
    private const val COMPOSE_BLUE_PILL_DARK_LONG = 0xFFA8C7FAL shl 32
    private const val COMPOSE_BLUE_PILL_DARK_FG_LONG = 0xFF062E6FL shl 32
    private const val COMPOSE_BLUE_PILL_LIGHT_LONG = 0xFFD3E3FDL shl 32
    private const val COMPOSE_BLUE_PILL_LIGHT_FG_LONG = 0xFF041E49L shl 32
    private const val DELETE_BTN_WRAPPED_TAG = 0x47585544
    private const val AUTO_LOAD_MORE_TARGET_THREADS = 80
    private const val AUTO_LOAD_MORE_UNRESOLVED_CAP = 200
    private const val AUTO_LOAD_MORE_COOLDOWN_MS = 1800L

    @Volatile
    private var ckvqOnLoadMoreField: Field? = null

    @Volatile
    private var ckvqOnLoadMoreResolved: Boolean = false

    @Volatile
    private var lastAutoLoadMoreRecentsSize: Int = -1

    @Volatile
    private var lastAutoLoadMoreAtMs: Long = 0L

    @Volatile
    private var lastTitlePersistAtMs: Long = 0L

    @Volatile
    private var projectChatPaddingActive: Boolean = false

    @Volatile
    private var latestUsageLimitsProvider: Any? = null

    @Volatile
    private var cachedProviderOwner: Any? = null

    @Volatile
    private var cachedProviderVm: Any? = null

    @Volatile
    private var lastQuotaRefreshAtMs: Long = 0L

    @Volatile
    private var lastProviderScheduleAtMs: Long = 0L

    @Volatile
    private var lastAcceptedQuota: QuotaSnapshot? = null

    @Volatile
    private var lastQuotaBroadcastAtMs: Long = 0L

    @Volatile
    private var latestSideNavHandler: Any? = null

    @Volatile
    private var sideNavNewChatMethod: Method? = null

    @Volatile
    private var sideNavLongPressMethod: Method? = null

    @Volatile
    private var latestGtglBuilder: ((threadId: String, title: String) -> Any)? = null

    @Volatile
    private var pendingSheetAutoClickRenameForConvId: String? = null

    @Volatile
    private var pendingSheetAutoClickRenameAtMs: Long = 0L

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

    @Volatile
    private var latestThreadsActionsProvider: Any? = null

    @Volatile
    private var latestThreadsActionsVmRef: WeakReference<Any>? = null

    @Volatile
    private var latestComposeActionHandler: Any? = null

    @Volatile
    private var composeActionInvokeMethod: Method? = null

    @Volatile
    private var composeRenameEnum: Any? = null

    @Volatile
    private var latestGtglClass: Class<*>? = null

    @Volatile
    private var loggedRenameMethodsOnce: Boolean = false

    @Volatile
    private var lastSentPrompt: String = ""

    @Volatile
    private var lastSentPromptAtMs: Long = 0L

    private val promptByConvId = ConcurrentHashMap<String, String>()
    private val runningThreadIds: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
    private val seenRecentsEverIds: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
    private val attemptedAutoRenameIds: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())

    @Volatile
    var pendingNativeDialogRenameTitle: String? = null

    @Volatile
    var pendingNativeDialogRenameAtMs: Long = 0L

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
        val sideNavHandler = latestSideNavHandler
        val newChatMethod = sideNavNewChatMethod
        if (sideNavHandler != null && newChatMethod != null) {
            val directOk = runCatching {
                newChatMethod.invoke(sideNavHandler)
                xlog(Log.INFO, "Triggered native SideNavActionHandler.${newChatMethod.name}() new chat")
                true
            }.onFailure { t ->
                xlog(Log.WARN, "triggerNativeNewChat direct handler failed: ${t.message}")
            }.getOrDefault(false)
            if (directOk) return true
        }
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
            if (force) {
                cachedProviderVm = null
                cachedProviderOwner = null
                if (activity != null) {
                    usageLimitsVmByActivity.remove(activity)
                }
            }

            fun resolveFromActivity(): Any? {
                if (activity == null || activity.isFinishing || activity.isDestroyed) return null
                return usageLimitsVmByActivity[activity] ?: run {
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
            }

            fun resolveFromProvider(allowCached: Boolean): Any {
                val provider = latestUsageLimitsProvider
                    ?: error("No Hilt Fragment or UsageLimitsViewModel provider ready yet")
                if (allowCached && cachedProviderOwner === provider && cachedProviderVm != null) {
                    return cachedProviderVm!!
                }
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
                return created
            }

            val fetchMethod = vmClass.declaredMethods.first { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.parameterCount == 1 &&
                    m.parameterTypes[0] == Context::class.java &&
                    m.returnType == Void.TYPE
            }.apply { isAccessible = true }

            val privateJobField = vmClass.declaredFields.firstOrNull { f ->
                !Modifier.isStatic(f.modifiers) &&
                    Modifier.isPrivate(f.modifiers) &&
                    !Modifier.isFinal(f.modifiers) &&
                    !f.type.isPrimitive
            }?.apply { isAccessible = true }

            var usedSource = "activity"
            var vm: Any = resolveFromActivity() ?: run {
                usedSource = "provider"
                resolveFromProvider(allowCached = !force)
            }
            fetchMethod.invoke(vm, ctx)

            val jobStr = runCatching { privateJobField?.get(vm)?.toString() }.getOrNull().orEmpty()
            if (jobStr.contains("Cancelled", ignoreCase = true) || jobStr.contains("Cancelling", ignoreCase = true)) {
                cachedProviderVm = null
                cachedProviderOwner = null
                if (activity != null) usageLimitsVmByActivity.remove(activity)
                if (latestUsageLimitsProvider != null) {
                    usedSource = "provider_retry"
                    vm = resolveFromProvider(allowCached = false)
                    fetchMethod.invoke(vm, ctx)
                }
            }
            val finalJobStr = runCatching { privateJobField?.get(vm)?.toString() }.getOrNull().orEmpty()
            xlog(
                Log.INFO,
                "Triggered background UsageLimitsViewModel.${fetchMethod.name}(Context) refresh (force=$force, source=$usedSource, job=${finalJobStr.take(40)})",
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
    var onIsActiveChatGenerating: (() -> Boolean)? = null

    @Volatile
    var onActiveThreadChanged: ((convId: String, title: String) -> Unit)? = null

    @Volatile
    var onAutoRenameCandidate: ((normConvId: String, rawThreadId: String, currentTitle: String, firstPrompt: String) -> Unit)? = null

    @Volatile
    var onAiRenameThreadRequested: ((rawThreadId: String, currentTitle: String) -> Unit)? = null

    fun recordSentPrompt(prompt: String?) {
        val clean = prompt.orEmpty().trim()
        if (clean.length < 4) return
        lastSentPrompt = clean
        lastSentPromptAtMs = System.currentTimeMillis()
        val curId = activeConvId
        if (curId.isNotEmpty() && !promptByConvId.containsKey(curId)) {
            promptByConvId[curId] = clean
        }
    }

    fun getCapturedPromptForConv(normId: String): String {
        val existing = promptByConvId[normId].orEmpty()
        if (existing.isNotEmpty()) return existing
        if (System.currentTimeMillis() - lastSentPromptAtMs < 120_000L) {
            return lastSentPrompt
        }
        return ""
    }

    fun markAutoRenameAttempted(normId: String) {
        if (normId.isNotEmpty()) attemptedAutoRenameIds.add(normId)
    }

    fun isAutoRenameAttempted(normId: String): Boolean =
        normId.isNotEmpty() && attemptedAutoRenameIds.contains(normId)

    private fun tryInvokeDirectRenameOnTarget(target: Any, gtgl: Any, rawId: String, newTitle: String): Boolean {
        val cls = target.javaClass
        val gtglCls = latestGtglClass ?: gtgl.javaClass
        val methods = cls.declaredMethods.filter { m ->
            !Modifier.isStatic(m.modifiers) && !m.isBridge && !m.isSynthetic && m.parameterCount == 2
        }
        if (!loggedRenameMethodsOnce) {
            val sigs = methods.joinToString(", ") { m ->
                "${m.name}(${m.parameterTypes.joinToString(",") { it.simpleName }}):${m.returnType.simpleName}"
            }
            xlog(Log.INFO, "Rename target ${cls.name} 2-arg methods: $sigs")
        }
        val gtglStrMethod = methods.firstOrNull { m ->
            m.parameterTypes[0].isAssignableFrom(gtglCls) && m.parameterTypes[1] == String::class.java
        }
        if (gtglStrMethod != null) {
            return runCatching {
                gtglStrMethod.isAccessible = true
                gtglStrMethod.invoke(target, gtgl, newTitle)
                xlog(Log.INFO, "Invoked direct native rename ${cls.simpleName}.${gtglStrMethod.name}(gtgl, \"$newTitle\")")
                true
            }.onFailure { t ->
                xlog(Log.WARN, "Direct rename (gtgl,String) failed: ${t.message}")
            }.getOrDefault(false)
        }
        val strStrMethod = methods.firstOrNull { m ->
            m.parameterTypes[0] == String::class.java && m.parameterTypes[1] == String::class.java &&
                (m.name.contains("rename", ignoreCase = true) || m.name.length <= 2)
        }
        if (strStrMethod != null && rawId.isNotEmpty()) {
            return runCatching {
                strStrMethod.isAccessible = true
                strStrMethod.invoke(target, rawId, newTitle)
                xlog(Log.INFO, "Invoked direct native rename ${cls.simpleName}.${strStrMethod.name}($rawId, \"$newTitle\")")
                true
            }.onFailure { t ->
                xlog(Log.WARN, "Direct rename (String,String) failed: ${t.message}")
            }.getOrDefault(false)
        }
        return false
    }

    fun renameThreadNatively(rawOrNormId: String, newTitle: String, fallbackTitle: String = ""): Boolean {
        val cleanTitle = newTitle.trim()
        if (cleanTitle.isEmpty()) return false
        val normId = ProjectStoreState.normalizeConvId(rawOrNormId)
        val known = knownThreadsByConvId[normId]
        val rawId = known?.rawThreadId?.ifEmpty { rawOrNormId }
            ?: if (rawOrNormId.startsWith("c_") || rawOrNormId.contains(":")) rawOrNormId else "$observedThreadIdPrefix$normId"
        val gtgl = known?.gtgl ?: runCatching {
            latestGtglBuilder?.invoke(rawId, fallbackTitle.ifEmpty { cleanTitle })
        }.getOrNull()
        if (gtgl == null) {
            xlog(Log.WARN, "renameThreadNatively: no gtgl available for $normId ($rawId)")
            return false
        }

        val vm = latestThreadsActionsVmRef?.get() ?: runCatching {
            val prov = latestThreadsActionsProvider ?: return@runCatching null
            val getM = prov.javaClass.methods.firstOrNull { it.name == "get" && it.parameterCount == 0 }
                ?: prov.javaClass.declaredMethods.firstOrNull { it.parameterCount == 0 && it.returnType != Void.TYPE }
            getM?.apply { isAccessible = true }?.invoke(prov)
        }.getOrNull()
        if (vm != null) {
            if (tryInvokeDirectRenameOnTarget(vm, gtgl, rawId, cleanTitle)) {
                loggedRenameMethodsOnce = true
                return true
            }
        }
        val sideNav = latestSideNavHandler
        if (sideNav != null) {
            if (tryInvokeDirectRenameOnTarget(sideNav, gtgl, rawId, cleanTitle)) {
                loggedRenameMethodsOnce = true
                return true
            }
        }
        loggedRenameMethodsOnce = true

        // Fallback 1: trigger native Compose RENAME action and auto-fill the native Rename dialog
        val handler = latestComposeActionHandler
        val invokeM = composeActionInvokeMethod
        val renameAction = composeRenameEnum
        if (handler != null && invokeM != null && renameAction != null) {
            pendingNativeDialogRenameTitle = cleanTitle
            pendingNativeDialogRenameAtMs = System.currentTimeMillis()
            val ok = runCatching {
                invokeM.invoke(handler, renameAction, gtgl)
                xlog(Log.INFO, "Triggered native Compose RENAME action for $normId -> \"$cleanTitle\"")
                true
            }.onFailure { t ->
                pendingNativeDialogRenameTitle = null
                xlog(Log.WARN, "Compose RENAME action fallback failed: ${t.message}")
            }.getOrDefault(false)
            if (ok) return true
        }

        // Fallback 2: open native thread actions sheet via SideNavHandler long-press -> auto-click Rename -> auto-submit dialog
        val snHandler = latestSideNavHandler
        val lpMethod = sideNavLongPressMethod
        if (snHandler != null && lpMethod != null) {
            pendingSheetAutoClickRenameForConvId = normId
            pendingSheetAutoClickRenameAtMs = System.currentTimeMillis()
            pendingNativeDialogRenameTitle = cleanTitle
            pendingNativeDialogRenameAtMs = System.currentTimeMillis()
            return runCatching {
                lpMethod.invoke(snHandler, gtgl)
                xlog(Log.INFO, "Triggered native SideNav long-press -> Rename dialog for $normId -> \"$cleanTitle\"")
                true
            }.onFailure { t ->
                pendingSheetAutoClickRenameForConvId = null
                pendingNativeDialogRenameTitle = null
                xlog(Log.WARN, "SideNav long-press rename fallback failed: ${t.message}")
            }.getOrDefault(false)
        }
        xlog(Log.WARN, "renameThreadNatively: no native handler ready (vm=${vm != null}, sideNav=${snHandler != null}, lp=${lpMethod != null})")
        return false
    }

    @Volatile
    var onPendingNewChatAssigned: ((projectId: String, projectName: String, convId: String, title: String) -> Unit)? = null

    @Volatile
    var onFooterAccountObserved: ((email: String, displayName: String) -> Unit)? = null

    @Volatile
    var onProjectsMigrated: (() -> Unit)? = null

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

    fun onDrawerOpened(context: Context? = appContext) {
        lastAutoLoadMoreRecentsSize = -1
        notifyStateChanged(context)
    }

    fun armPendingNewChatForProject(projectId: String, projectName: String) {
        val baseline = HashSet<String>(knownThreadsByConvId.size + lastSeenRecentsOrderedIds.size)
        baseline.addAll(knownThreadsByConvId.keys)
        baseline.addAll(lastSeenRecentsOrderedIds)
        val fromId = activeConvId
        activeConvId = ""
        activeChatTitle = ""
        pendingNewChatTarget = PendingNewChatTarget(
            projectId = projectId,
            projectName = projectName,
            fromConvId = fromId,
            existingConvIds = baseline,
            armedAtMs = System.currentTimeMillis(),
        )
        xlog(
            Log.INFO,
            "Armed pending new chat for project '$projectName' ($projectId) with ${baseline.size} baseline threads (from='$fromId')",
        )
    }

    fun onAccountChanged(context: Context? = appContext, accountId: String) {
        knownThreadsByConvId.clear()
        knownThreadsByTitle.clear()
        syntheticChatTargets.clear()
        activeConvId = ""
        activeChatTitle = ""
        pendingDeleteCandidate = null
        pendingNewChatTarget = null
        lastSeenRecentsOrderedIds = emptyList()
        recentlyPrunedAtMs.clear()
        lastAutoLoadMoreRecentsSize = -1
        cachedProjects = null
        lastCacheLoadMs = 0L
        xlog(Log.INFO, "Switched active Gemini account to id=$accountId; reloaded scoped Projects")
        notifyStateChanged(context)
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
            autoHighInstalled.get() && quotaInstalled.get() && mentionsInstalled.get()
        ) {
            return
        }

        val map = RobinDexResolver.resolveOrScan(ctx, classLoader, ::xlog) ?: return
        if (!sideNavInstalled.get()) installSideNavHooks(module, classLoader, map)
        if (!composeMenuInstalled.get()) installComposeThreadMenuHooks(module, classLoader, map)
        if (!threadSheetInstalled.get()) installThreadSheetHooks(module, classLoader, map)
        if (!autoHighInstalled.get()) installAutoHighHooks(module, classLoader, map)
        if (!quotaInstalled.get()) installQuotaHooks(module, classLoader, map)
        if (!mentionsInstalled.get()) installMentionsHooks(module, classLoader, map)
        if (!customizeConnectorsInstalled.get()) installCustomizeConnectorsTabHook(module, classLoader)
        if (!dialogRenameInstalled.get()) installDialogRenameHook(module)

        val okCount = listOf(
            sideNavInstalled.get(),
            composeMenuInstalled.get(),
            threadSheetInstalled.get(),
            autoHighInstalled.get(),
            quotaInstalled.get(),
            mentionsInstalled.get(),
        ).count { it }
        activeHookSummary = "DexKit $okCount/6 (${map.hostVersionName})"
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
        if (map.sideNavComposeClass.isEmpty() || map.screenArgsClass.isEmpty() ||
            map.uiStateClass.isEmpty() || map.sectionHeaderClass.isEmpty() ||
            map.quickLinkClass.isEmpty() || map.quickLinkEnumClass.isEmpty() ||
            map.folderItemClass.isEmpty() || map.threadItemClass.isEmpty() ||
            map.sideNavHandlerClass.isEmpty() || map.longClickLambdaClass.isEmpty() ||
            map.kotlinUnitClass.isEmpty()
        ) {
            xlog(Log.WARN, "SideNav hooks skipped: incomplete DexKit symbol map")
            return
        }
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

            val enumConsts = ckunClass.enumConstants?.filterIsInstance<Enum<*>>().orEmpty()
            val newProjectEnum = enumConsts.firstOrNull { it.name == "NEW_SUPERPROJECT" }
                ?: enumConsts.firstOrNull { it.name.contains("PROJECT", ignoreCase = true) }
                ?: enumConsts.firstOrNull()
                ?: error("No enum constants found on ${ckunClass.name}")
            val newChatEnum = enumConsts.firstOrNull { it.name == "NEW_CHAT" }
                ?: enumConsts.firstOrNull { it.name.contains("NEW_CHAT", ignoreCase = true) }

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
            val ckvgIntField = ckvgClassRef?.instanceFieldsOfType(Int::class.javaPrimitiveType)?.firstOrNull()
            val ckvgObjFields = ckvgClassRef?.declaredFields
                ?.filter { !Modifier.isStatic(it.modifiers) && !it.type.isPrimitive }
                ?.onEach { it.isAccessible = true }
                .orEmpty()
            val cktmClass = Class.forName(map.sideNavHandlerClass, false, cl)
            sideNavNewChatMethod = map.newChatClickMethod.takeIf { it.isNotEmpty() }?.let { mName ->
                cktmClass.declaredMethods.firstOrNull { m ->
                    !Modifier.isStatic(m.modifiers) &&
                        m.name == mName &&
                        m.parameterCount == 0 &&
                        m.returnType == Void.TYPE
                }?.apply { isAccessible = true }
            }
            val cktqClass = Class.forName(map.longClickLambdaClass, false, cl)
            val cktqObjFields = cktqClass.declaredFields
                .filter { !Modifier.isStatic(it.modifiers) && !it.type.isPrimitive }
                .onEach { it.isAccessible = true }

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
            val ckuwStateField = ckuwClass.instanceFieldsOfType(Int::class.javaPrimitiveType).firstOrNull()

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

            fun buildGtak(id: String, displayTitle: String, iconId: Int, hasUnread: Boolean = false): Any {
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
                gtakUnreadField?.setBoolean(inst, hasUnread)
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
                        for (f in ckvqAllInstanceFields) {
                            val v = f.get(origCkvq) ?: continue
                            if (cktmClass.isInstance(v)) {
                                latestSideNavHandler = v
                            }
                            if (v.javaClass != cktqClass &&
                                v.javaClass.interfaces.any { it.name == "kotlin.jvm.functions.Function1" } &&
                                hookedSectionToggleClasses.add(v.javaClass.name)
                            ) {
                                runCatching {
                                    val fnMethod = v.javaClass.declaredMethods.firstOrNull { m ->
                                        !Modifier.isStatic(m.modifiers) &&
                                            m.parameterCount == 1 &&
                                            !m.isBridge &&
                                            !m.isSynthetic &&
                                            m.parameterTypes[0] == Any::class.java
                                    }?.apply { isAccessible = true }
                                    if (fnMethod != null) {
                                        module.hook(fnMethod)
                                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                            .intercept { fnChain ->
                                                if (fnChain.getArg(0) == "projects") {
                                                    val ctx = appContext
                                                    if (ctx != null) {
                                                        val cur = CompanionBridge.loadProjects(ctx)
                                                        CompanionBridge.saveProjects(
                                                            ctx,
                                                            cur.copy(sectionCollapsed = !cur.sectionCollapsed),
                                                        )
                                                        notifyStateChanged(ctx)
                                                        return@intercept hvudUnit
                                                    }
                                                }
                                                fnChain.proceed()
                                            }
                                    }
                                }
                            }
                            if (ckvgClassRef != null && ckvgClassRef.isInstance(v)) {
                                if (latestSideNavHandler == null) {
                                    for (sf in ckvgObjFields) {
                                        val sv = sf.get(v)
                                        if (sv != null && cktmClass.isInstance(sv)) {
                                            latestSideNavHandler = sv
                                            break
                                        }
                                    }
                                }
                                val isQuickLinkCase = ckvgIntField == null ||
                                    runCatching { ckvgIntField.getInt(v) == 0 }.getOrDefault(false)
                                if (isQuickLinkCase) {
                                    latestQuickLinkHandler = v
                                }
                            }
                            if (cktqClass.isInstance(v)) {
                                for (tf in cktqObjFields) {
                                    val holder = tf.get(v) ?: continue
                                    if (cktmClass.isInstance(holder)) {
                                        latestSideNavHandler = holder
                                    } else if (!holder.javaClass.name.startsWith("java.")) {
                                        val hFields = instanceFieldsCache.getOrPut(holder.javaClass) {
                                            holder.javaClass.declaredFields
                                                .filter { !Modifier.isStatic(it.modifiers) && !it.type.isPrimitive }
                                                .onEach { it.isAccessible = true }
                                                .toTypedArray()
                                        }
                                        for (hf in hFields) {
                                            val hv = hf.get(holder) ?: continue
                                            if (cktmClass.isInstance(hv)) {
                                                latestSideNavHandler = hv
                                            } else if (ckvgClassRef != null && ckvgClassRef.isInstance(hv)) {
                                                val isQl = ckvgIntField == null ||
                                                    runCatching { ckvgIntField.getInt(hv) == 0 }.getOrDefault(false)
                                                if (isQl) latestQuickLinkHandler = hv
                                            }
                                        }
                                    }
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
                                val nextName = (ckurStringFields[1].get(ckur) as? String).orEmpty().trim()
                                var nextEmail = ""
                                for (sf in ckurStringFields) {
                                    val s = (sf.get(ckur) as? String).orEmpty().trim()
                                    if (s.contains('@') && !s.contains(' ')) {
                                        nextEmail = s.lowercase(Locale.US)
                                        break
                                    }
                                }
                                val changed = nextName != footerAccountName || nextEmail != footerAccountEmail
                                footerAccountName = nextName
                                if (nextEmail.isNotEmpty()) footerAccountEmail = nextEmail
                                if (changed || CompanionBridge.activeAccountKey.isEmpty()) {
                                    onFooterAccountObserved?.invoke(footerAccountEmail, footerAccountName)
                                }
                            }
                        }

                        val recentsHeader = bodyList.firstOrNull {
                            it != null && it.javaClass == ckupClass && ckupIdField.get(it) == "recents"
                        }
                        var recentsTotalSize = 0
                        var recentsRealThreadCount = 0
                        var recentsHasLoaderTail = false
                        var recentsCollapsed = false
                        val seenNormIds = LinkedHashSet<String>()
                        if (recentsHeader != null) {
                            recentsCollapsed = ckupBoolFields.firstOrNull()?.let {
                                runCatching { it.getBoolean(recentsHeader) }.getOrDefault(false)
                            } ?: false
                            @Suppress("UNCHECKED_CAST")
                            val recChildren = ckupChildrenField.get(recentsHeader) as? List<Any?> ?: emptyList()
                            recentsTotalSize = recChildren.size
                            recentsHasLoaderTail = recChildren.lastOrNull()?.toString()?.startsWith("Loader(") == true
                            for (child in recChildren) {
                                if (child != null && child.javaClass == ckuwClass) {
                                    recentsRealThreadCount++
                                    val gtgl = ckuwFieldB.get(child) ?: continue
                                    val rawE = (gtglIdField.get(gtgl) as? String)?.trim().orEmpty()
                                    val title = (gtglTitleField.get(gtgl) as? String)?.trim().orEmpty()
                                    if (rawE.isEmpty() || rawE.startsWith("gxu_item::")) continue
                                    if (rawE.startsWith("c_")) observedThreadIdPrefix = "c_"
                                    else if (!rawE.contains(":")) observedThreadIdPrefix = ""
                                    val normId = ProjectStoreState.normalizeConvId(rawE)
                                    val selected = ckuwFieldA.getBoolean(child)
                                    val convState = ckuwStateField?.let {
                                        runCatching { it.getInt(child) }.getOrDefault(7)
                                    } ?: 7
                                    val isRunning = convState == 2 || RobinDexResolver.detectThreadRunning(
                                        runCatching { child.toString() }.getOrDefault(""),
                                        runCatching { gtgl.toString() }.getOrDefault(""),
                                    )
                                    val kt = KnownThread(
                                        normConvId = normId,
                                        rawThreadId = rawE,
                                        title = title,
                                        gtgl = gtgl,
                                        isSelected = selected,
                                        isRunning = isRunning,
                                        nativeThreadItem = child,
                                        recencyRank = recentsRealThreadCount - 1,
                                    )
                                    if (normId.isNotEmpty()) {
                                        val isBrandNew = seenRecentsEverIds.isNotEmpty() && !seenRecentsEverIds.contains(normId)
                                        seenRecentsEverIds.add(normId)
                                        seenNormIds.add(normId)
                                        knownThreadsByConvId[normId] = kt

                                        val wasRunning = runningThreadIds.contains(normId)
                                        if (isRunning) {
                                            runningThreadIds.add(normId)
                                        } else if (wasRunning) {
                                            runningThreadIds.remove(normId)
                                        }

                                        if ((isBrandNew || (wasRunning && !isRunning)) &&
                                            System.currentTimeMillis() - lastSentPromptAtMs < 120_000L &&
                                            lastSentPrompt.isNotEmpty() &&
                                            !promptByConvId.containsKey(normId)
                                        ) {
                                            promptByConvId[normId] = lastSentPrompt
                                        }

                                        val settings = ensureFreshCache()?.first
                                        if (settings?.hasValidAutoRename == true &&
                                            !isRunning &&
                                            !attemptedAutoRenameIds.contains(normId)
                                        ) {
                                            val capturedPrompt = promptByConvId[normId].orEmpty()
                                            val justFinished = wasRunning || isBrandNew
                                            val looksBroken = dev.nonlog.geminicompanion.storage.AiAutoRenameClient.shouldAutoRenameTitle(title, capturedPrompt)
                                            if (justFinished || looksBroken) {
                                                val delayMs = if (justFinished) 3800L else 600L
                                                mainHandler.postDelayed({
                                                    val latestKt = knownThreadsByConvId[normId] ?: kt
                                                    if (!latestKt.isRunning && !attemptedAutoRenameIds.contains(normId)) {
                                                        val pText = promptByConvId[normId].orEmpty()
                                                        if (dev.nonlog.geminicompanion.storage.AiAutoRenameClient.shouldAutoRenameTitle(latestKt.title, pText)) {
                                                            onAutoRenameCandidate?.invoke(normId, latestKt.rawThreadId, latestKt.title, pText)
                                                        } else {
                                                            attemptedAutoRenameIds.add(normId)
                                                        }
                                                    }
                                                }, delayMs)
                                            }
                                        }
                                    }
                                    if (title.isNotEmpty()) knownThreadsByTitle[title.lowercase(Locale.US)] = kt
                                    if (selected) {
                                        val prevId = activeConvId
                                        activeConvId = normId
                                        activeChatTitle = title
                                        if (normId.isNotEmpty() && normId != prevId) {
                                            onActiveConversationSwitched(prevId, normId)
                                            mainHandler.post { onActiveThreadChanged?.invoke(normId, title) }
                                        }
                                    }
                                }
                            }
                            if (seenNormIds.isNotEmpty()) {
                                for ((cid, oldKt) in knownThreadsByConvId.entries) {
                                    if (!seenNormIds.contains(cid) && (oldKt.isRunning || oldKt.recencyRank != Int.MAX_VALUE)) {
                                        val cleared = oldKt.copy(isRunning = false, recencyRank = Int.MAX_VALUE)
                                        knownThreadsByConvId[cid] = cleared
                                        if (oldKt.title.isNotEmpty()) {
                                            knownThreadsByTitle[oldKt.title.lowercase(Locale.US)] = cleared
                                        }
                                    }
                                }
                                val nowUptime = android.os.SystemClock.uptimeMillis()
                                val pendingDel = pendingDeleteCandidate
                                if (pendingDel != null) {
                                    val ageMs = nowUptime - pendingDel.requestedAtMs
                                    if (ageMs > 60_000L) {
                                        pendingDeleteCandidate = null
                                    } else if (
                                        !seenNormIds.contains(pendingDel.normConvId) &&
                                        seenNormIds.size >= lastSeenRecentsOrderedIds.size - 3
                                    ) {
                                        pendingDeleteCandidate = null
                                        knownThreadsByConvId.remove(pendingDel.normConvId)
                                        recentlyPrunedAtMs[pendingDel.normConvId] = nowUptime
                                        mainHandler.post {
                                            onRemoveThreadFromProject?.invoke(pendingDel.rawThreadId, pendingDel.title)
                                        }
                                    }
                                }
                                // Do NOT speculatively auto-prune chats that temporarily disappear from
                                // Recents during pagination, filtering, or reload — that poisons WebDAV
                                // removedChats tombstones and wipes valid project assignments across devices.
                                lastSeenRecentsOrderedIds = ArrayList(seenNormIds)
                                val pendingNew = pendingNewChatTarget
                                if (pendingNew != null) {
                                    if (System.currentTimeMillis() - pendingNew.armedAtMs > 15 * 60_000L) {
                                        pendingNewChatTarget = null
                                    } else {
                                        val matchedId = if (pendingNew.existingConvIds.isNotEmpty()) {
                                            val selectedNew = activeConvId.takeIf {
                                                it.isNotEmpty() &&
                                                    it != pendingNew.fromConvId &&
                                                    !pendingNew.existingConvIds.contains(it)
                                            }
                                            selectedNew ?: seenNormIds.take(5).firstOrNull { cid ->
                                                cid.isNotEmpty() &&
                                                    cid != pendingNew.fromConvId &&
                                                    !pendingNew.existingConvIds.contains(cid)
                                            }
                                        } else {
                                            activeConvId.takeIf { it.isNotEmpty() && it != pendingNew.fromConvId }
                                        }
                                        if (!matchedId.isNullOrEmpty()) {
                                            pendingNewChatTarget = null
                                            val matchedTitle = knownThreadsByConvId[matchedId]?.title?.ifBlank { "New chat" } ?: "New chat"
                                            appContext?.let { hCtx ->
                                                runCatching {
                                                    val updated = CompanionBridge.loadProjects(hCtx)
                                                        .assignChat(pendingNew.projectId, matchedId, matchedTitle)
                                                    CompanionBridge.saveProjects(hCtx, updated)
                                                    refreshCache(hCtx)
                                                }.onFailure { t ->
                                                    xlog(Log.WARN, "Failed to auto-assign new chat $matchedId to ${pendingNew.projectName}: ${t.message}")
                                                }
                                            }
                                            xlog(Log.INFO, "Auto-assigned new chat $matchedId ('$matchedTitle') to project '${pendingNew.projectName}' (${pendingNew.projectId})")
                                            mainHandler.post {
                                                onPendingNewChatAssigned?.invoke(pendingNew.projectId, pendingNew.projectName, matchedId, matchedTitle)
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        var pair = ensureFreshCache() ?: return@runCatching
                        if (pair.second.projects.isEmpty() && seenNormIds.isNotEmpty()) {
                            appContext?.let { hCtx ->
                                if (CompanionBridge.maybeMigrateLegacyProjectsByOverlap(hCtx, seenNormIds)) {
                                    refreshCache(hCtx)
                                    pair = ensureFreshCache() ?: pair
                                    mainHandler.post { onProjectsMigrated?.invoke() }
                                }
                            }
                        }
                        val (settings, projState) = pair
                        if (!recentsHasLoaderTail && seenNormIds.isNotEmpty() && settings.projectsEnabled) {
                            val nowWall = System.currentTimeMillis()
                            val nowUptime = android.os.SystemClock.uptimeMillis()
                            var totalWithId = 0
                            var matchedCount = 0
                            val ghostCandidates = ArrayList<ProjectChatItem>()
                            for (proj in projState.projects) {
                                for (chat in proj.items) {
                                    val normCid = ProjectStoreState.normalizeConvId(chat.convId)
                                    if (normCid.isEmpty()) continue
                                    totalWithId++
                                    if (seenNormIds.contains(normCid)) {
                                        matchedCount++
                                    } else if (nowWall - chat.addedAt > 30_000L) {
                                        ghostCandidates.add(chat)
                                    }
                                }
                            }
                            // Only prune ghosts when recents clearly belongs to the same account as projState.
                            val sameAccountVerified = totalWithId <= 3 || matchedCount > 0
                            if (sameAccountVerified && ghostCandidates.isNotEmpty() && ghostCandidates.size <= 10) {
                                for (ghost in ghostCandidates) {
                                    val normCid = ProjectStoreState.normalizeConvId(ghost.convId)
                                    val lastPruned = recentlyPrunedAtMs[normCid] ?: 0L
                                    if (nowUptime - lastPruned < 5_000L) continue
                                    recentlyPrunedAtMs[normCid] = nowUptime
                                    knownThreadsByConvId.remove(normCid)
                                    xlog(Log.INFO, "Auto-pruned ghost conversation $normCid from Project (full history loaded)")
                                    mainHandler.post {
                                        onRemoveThreadFromProject?.invoke(ghost.convId, ghost.title)
                                    }
                                }
                            }
                        }
                        if (!settings.enabled || !settings.projectsEnabled) {
                            if (inCkuy !== origCkuy) {
                                val restoredCkvq = shallowClone(origCkvq)
                                ckvqUiStateField.set(restoredCkvq, origCkuy)
                                return@intercept chain.proceed(arrayOf(restoredCkvq, chain.getArg(1), chain.getArg(2)))
                            }
                            return@runCatching
                        }

                        val projectChildren = ArrayList<Any>()
                        val newProjId = "gxu_nav_new_project"
                        if (isComposePainterIconHookActive) {
                            customProjectDrawableById[newProjId] = ProjectIconCatalog.PLUS_NAV_ICON.syntheticResId
                        }
                        val newProjGtak = buildGtak(newProjId, "New project", 1, hasUnread = false)
                        projectChildren.add(ckuvCtor.newInstance(false, newProjGtak, 7, false))
                        val nextHighlightedLabels = HashSet<String>()
                        val pendingTitleUpdates = HashMap<String, String>()
                        val activeChatGenerating = activeConvId.isNotEmpty() &&
                            runCatching { onIsActiveChatGenerating?.invoke() == true }.getOrDefault(false)

                        for (proj in projState.projects) {
                            for (chat in proj.items) {
                                val normCid = ProjectStoreState.normalizeConvId(chat.convId)
                                if (normCid.isNotEmpty()) {
                                    val liveTitle = knownThreadsByConvId[normCid]?.title?.trim().orEmpty()
                                    if (liveTitle.isNotEmpty() && liveTitle != chat.title) {
                                        pendingTitleUpdates[normCid] = liveTitle
                                    }
                                }
                            }
                            val label = if (proj.items.isNotEmpty()) {
                                "${proj.name}  ·  ${proj.items.size}"
                            } else {
                                proj.name
                            }
                            val isProjActive = activeConvId.isNotEmpty() && proj.items.any {
                                ProjectStoreState.normalizeConvId(it.convId) == activeConvId
                            }
                            val isProjRunning = proj.items.any { chat ->
                                val normCid = ProjectStoreState.normalizeConvId(chat.convId)
                                val matched = knownThreadsByConvId[normCid]
                                    ?: knownThreadsByTitle[chat.title.trim().lowercase(Locale.US)]
                                matched?.isRunning == true ||
                                    (activeChatGenerating && normCid.isNotEmpty() && normCid == activeConvId)
                            }
                            val isProjHighlighted = isProjActive || isProjRunning
                            if (isProjHighlighted) {
                                nextHighlightedLabels.add(label)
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
                            val gtak = buildGtak(
                                gtakId,
                                label,
                                proj.iconId.coerceIn(1, 19),
                                hasUnread = false,
                            )
                            val folderConvState = if (isProjRunning) 2 else 7
                            val folderItem = ckuvCtor.newInstance(isProjHighlighted, gtak, folderConvState, false)
                            projectChildren.add(folderItem)

                            if (!proj.collapsed) {
                                val resolvedChats = proj.items.mapIndexed { idx, chat ->
                                    val normCid = ProjectStoreState.normalizeConvId(chat.convId)
                                    val matched = knownThreadsByConvId[normCid]
                                        ?: knownThreadsByTitle[chat.title.trim().lowercase(Locale.US)]
                                    Triple(chat, normCid, matched) to idx
                                }
                                val orderedChats = resolvedChats
                                    .sortedWith(
                                        compareBy<Pair<Triple<ProjectChatItem, String, KnownThread?>, Int>>(
                                            {
                                                val (_, normCid, matched) = it.first
                                                val running = matched?.isRunning == true ||
                                                    (activeChatGenerating && normCid.isNotEmpty() && normCid == activeConvId)
                                                if (running) 0 else 1
                                            },
                                            { it.first.third?.recencyRank ?: Int.MAX_VALUE },
                                            { -it.first.first.addedAt },
                                            { it.second },
                                        )
                                    )
                                    .map { it.first }
                                for ((chat, normCid, matched) in orderedChats) {
                                    val displayTitle = matched?.title?.takeIf { it.isNotBlank() } ?: chat.title
                                    val synId = "gxu_item::${proj.id}::${chat.convId}"
                                    syntheticChatTargets[synId] = SyntheticChatTarget(
                                        projectId = proj.id,
                                        normConvId = normCid,
                                        title = displayTitle,
                                        matchedGtgl = matched?.gtgl,
                                    )
                                    val titlePrefix = if (projectChatPaddingActive) PROJECT_CHAT_MARKER else PROJECT_CHAT_INDENT
                                    val synGtgl = buildGtgl(matched?.gtgl, synId, "$titlePrefix$displayTitle")
                                    val isChatSelected = matched?.isSelected == true ||
                                        (normCid.isNotEmpty() && normCid == activeConvId)
                                    val isChatRunning = matched?.isRunning == true ||
                                        (activeChatGenerating && normCid.isNotEmpty() && normCid == activeConvId)
                                    val isChatHighlighted = isChatSelected || isChatRunning
                                    val chatConvState = if (isChatRunning) 2 else 7
                                    val synThreadItem = matched?.nativeThreadItem?.let { nativeItem ->
                                        runCatching {
                                            shallowClone(nativeItem).also { cloned ->
                                                ckuwFieldA.setBoolean(cloned, isChatHighlighted)
                                                ckuwFieldB.set(cloned, synGtgl)
                                                if (isChatRunning) {
                                                    ckuwStateField?.setInt(cloned, 2)
                                                }
                                            }
                                        }.getOrNull()
                                    } ?: ckuwCtor.newInstance(isChatHighlighted, synGtgl, false, chatConvState, false, false)
                                    projectChildren.add(synThreadItem)
                                }
                            }
                        }
                        highlightedProjectLabels = nextHighlightedLabels
                        if (pendingTitleUpdates.isNotEmpty()) {
                            val nowPersistMs = android.os.SystemClock.uptimeMillis()
                            if (nowPersistMs - lastTitlePersistAtMs >= 3000L) {
                                lastTitlePersistAtMs = nowPersistMs
                                val updatesSnapshot = HashMap(pendingTitleUpdates)
                                mainHandler.post {
                                    val ctx = appContext ?: return@post
                                    runCatching {
                                        val cur = CompanionBridge.loadProjects(ctx)
                                        val nowWall = System.currentTimeMillis()
                                        var changed = false
                                        val nextProjects = cur.projects.map { p ->
                                            var pChanged = false
                                            val nextItems = p.items.map { it ->
                                                val cid = ProjectStoreState.normalizeConvId(it.convId)
                                                val fresh = updatesSnapshot[cid]
                                                if (!fresh.isNullOrBlank() && fresh != it.title) {
                                                    pChanged = true
                                                    changed = true
                                                    it.copy(title = fresh)
                                                } else {
                                                    it
                                                }
                                            }
                                            if (pChanged) p.copy(items = nextItems, updatedAt = nowWall) else p
                                        }
                                        if (changed) {
                                            val nextState = cur.copy(projects = nextProjects, updatedAt = nowWall)
                                            CompanionBridge.saveProjects(ctx, nextState)
                                            cachedProjects = nextState
                                            lastCacheLoadMs = nowWall
                                        }
                                    }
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

                        // Auto-prefetch All (recents) next pages when Projects pushes All below initial viewport.
                        // If any Project still references chats not yet seen in All, keep prefetching up to
                        // AUTO_LOAD_MORE_UNRESOLVED_CAP so full history is reached and deleted ghost chats prune.
                        val hasUnresolvedProjectChats = seenNormIds.isNotEmpty() && projState.projects.any { proj ->
                            proj.items.any { chat ->
                                val cid = ProjectStoreState.normalizeConvId(chat.convId)
                                cid.isNotEmpty() && !seenNormIds.contains(cid)
                            }
                        }
                        val effectivePrefetchTarget = if (hasUnresolvedProjectChats) {
                            AUTO_LOAD_MORE_UNRESOLVED_CAP
                        } else {
                            AUTO_LOAD_MORE_TARGET_THREADS
                        }
                        if (recentsRealThreadCount >= effectivePrefetchTarget) {
                            lastAutoLoadMoreRecentsSize = -1
                        } else if (recentsHeader != null &&
                            !recentsCollapsed &&
                            recentsHasLoaderTail &&
                            recentsRealThreadCount in 1 until effectivePrefetchTarget &&
                            projectChildren.size > 1
                        ) {
                            val nowMs = android.os.SystemClock.uptimeMillis()
                            val sizeChanged = recentsTotalSize != lastAutoLoadMoreRecentsSize
                            val cooldownPassed = nowMs - lastAutoLoadMoreAtMs >= AUTO_LOAD_MORE_COOLDOWN_MS
                            if (sizeChanged && cooldownPassed) {
                                if (!ckvqOnLoadMoreResolved) {
                                    ckvqOnLoadMoreResolved = true
                                    val token = runCatching { RobinDexResolver.extractOnLoadMoreToken(origCkvq.toString()) }.getOrNull()
                                    if (token != null) {
                                        ckvqOnLoadMoreField = ckvqAllInstanceFields.firstOrNull { f ->
                                            val v = runCatching { f.get(origCkvq) }.getOrNull() ?: return@firstOrNull false
                                            val hasZeroArgInvoke = v.javaClass.methods.any { m ->
                                                m.name == "invoke" && m.parameterCount == 0
                                            }
                                            hasZeroArgInvoke && runCatching { v.toString() == token }.getOrDefault(false)
                                        }
                                        xlog(
                                            Log.INFO,
                                            "Resolved ThreadsIaScreenV3Args.onLoadMore field: ${ckvqOnLoadMoreField?.name ?: "none"}",
                                        )
                                    }
                                }
                                val loadMoreFn = ckvqOnLoadMoreField?.let { runCatching { it.get(origCkvq) }.getOrNull() }
                                val invokeMethod = loadMoreFn?.javaClass?.methods?.firstOrNull { m ->
                                    m.name == "invoke" && m.parameterCount == 0
                                }
                                if (loadMoreFn != null && invokeMethod != null) {
                                    lastAutoLoadMoreRecentsSize = recentsTotalSize
                                    lastAutoLoadMoreAtMs = nowMs
                                    mainHandler.post {
                                        runCatching {
                                            invokeMethod.invoke(loadMoreFn)
                                            xlog(
                                                Log.INFO,
                                                "Auto-triggered All onLoadMore prefetch (threads=$recentsRealThreadCount, total=$recentsTotalSize)",
                                            )
                                        }.onFailure { err ->
                                            xlog(Log.WARN, "Auto onLoadMore prefetch failed: ${err.message}")
                                        }
                                    }
                                }
                            }
                        }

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
                                chain.thisObject?.let { latestQuickLinkHandler = it }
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
            val cktmFolderTap = cktmClass.declaredMethods.first {
                it.parameterCount == 2 &&
                    it.parameterTypes[0] == gtakClass &&
                    it.parameterTypes[1] == Boolean::class.javaPrimitiveType
            }.apply { isAccessible = true }
            module.hook(cktmFolderTap)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    chain.thisObject?.let { latestSideNavHandler = it }
                    val gtak = chain.getArg(0)
                    val id = if (gtak != null) gtakIdField.get(gtak) as? String else null
                    if (id == "gxu_nav_connectors") {
                        mainHandler.post { triggerConnectorsSettings() }
                        return@intercept null
                    }
                    if (id == "gxu_nav_new_project") {
                        mainHandler.post { onNewProjectClicked?.invoke() }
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
                        pendingDeleteCandidate = null
                        val target = syntheticChatTargets[rawE]
                        if (target != null) {
                            if (target.normConvId.isNotEmpty() && !target.normConvId.startsWith("title:")) {
                                val prevId = activeConvId
                                activeConvId = target.normConvId
                                if (target.title.isNotEmpty()) activeChatTitle = target.title
                                if (target.normConvId != prevId) {
                                    onActiveConversationSwitched(prevId, target.normConvId)
                                }
                            }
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
                    } else if (!rawE.isNullOrBlank()) {
                        val normId = ProjectStoreState.normalizeConvId(rawE)
                        if (normId.isNotEmpty()) {
                            val prevId = activeConvId
                            activeConvId = normId
                            val t = (runCatching { gtglTitleField.get(gtgl) as? String }.getOrNull())?.trim().orEmpty()
                            if (t.isNotEmpty()) activeChatTitle = t
                            if (normId != prevId) {
                                onActiveConversationSwitched(prevId, normId)
                            }
                        }
                    }
                    chain.proceed()
                }

            val cktmLongPress = cktmClass.declaredMethods.firstOrNull {
                it.parameterCount == 1 && it.parameterTypes[0] == gtglClass
            }?.apply { isAccessible = true }
            sideNavLongPressMethod = cktmLongPress
            latestGtglBuilder = { tid, tTitle -> buildGtgl(null, tid, tTitle) }
            if (cktmLongPress != null) {
                module.hook(cktmLongPress)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        latestSideNavHandler = chain.thisObject
                        val gtgl = chain.getArg(0)
                        if (gtgl != null) {
                            val rawE = (gtglIdField.get(gtgl) as? String).orEmpty()
                            val rawTitle = (gtglTitleField.get(gtgl) as? String).orEmpty()
                            val realId = if (rawE.startsWith("gxu_item::")) {
                                rawE.split("::").getOrNull(2).orEmpty()
                            } else {
                                rawE
                            }
                            val cleanTitle = rawTitle.trimStart('\u200B', '\u00A0', ' ').trim()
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
                        } else if (arg.javaClass == ckuoClass && ckvgClassRef != null) {
                            for (f in cktqObjFields) {
                                val v = runCatching { f.get(chain.thisObject) }.getOrNull()
                                if (v != null && ckvgClassRef.isInstance(v)) {
                                    latestQuickLinkHandler = v
                                    break
                                }
                            }
                        } else if (arg.javaClass == ckuvClass) {
                            val gtak = ckuvFieldB.get(arg)
                            val id = if (gtak != null) gtakIdField.get(gtak) as? String else null
                            if (id == "gxu_nav_new_project" || id == "gxu_nav_connectors" || id == "gxu_nav_more") {
                                val isShortClick = cktqObjFields.any { f ->
                                    runCatching { ckvqClass.isInstance(f.get(chain.thisObject)) }.getOrDefault(false)
                                }
                                if (isShortClick) {
                                    when (id) {
                                        "gxu_nav_new_project" -> mainHandler.post { onNewProjectClicked?.invoke() }
                                        "gxu_nav_connectors" -> mainHandler.post { triggerConnectorsSettings() }
                                        "gxu_nav_more" -> mainHandler.post { onMoreNavClicked?.invoke() }
                                    }
                                }
                                // Never leak synthetic nav IDs into Google's native notebook long-press handler
                                return@intercept hvudUnit
                            }
                            if (id != null && id.startsWith("gxu_proj_")) {
                                val projId = id.removePrefix("gxu_proj_")
                                val isShortClick = cktqObjFields.any { f ->
                                    runCatching { ckvqClass.isInstance(f.get(chain.thisObject)) }.getOrDefault(false)
                                }
                                if (isShortClick) {
                                    mainHandler.post { onProjectFolderClicked?.invoke(projId) }
                                    return@intercept hvudUnit
                                }
                                if (latestSideNavHandler == null) {
                                    for (tf in cktqObjFields) {
                                        val holder = runCatching { tf.get(chain.thisObject) }.getOrNull() ?: continue
                                        if (cktmClass.isInstance(holder)) {
                                            latestSideNavHandler = holder
                                            break
                                        } else if (!holder.javaClass.name.startsWith("java.")) {
                                            val hFields = instanceFieldsCache.getOrPut(holder.javaClass) {
                                                holder.javaClass.declaredFields
                                                    .filter { !Modifier.isStatic(it.modifiers) && !it.type.isPrimitive }
                                                    .onEach { it.isAccessible = true }
                                                    .toTypedArray()
                                            }
                                            for (hf in hFields) {
                                                val hv = runCatching { hf.get(holder) }.getOrNull() ?: continue
                                                if (cktmClass.isInstance(hv)) {
                                                    latestSideNavHandler = hv
                                                    break
                                                }
                                            }
                                        }
                                    }
                                }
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
                        ctor.parameterCount >= 4 &&
                            ctor.parameterTypes.any { it == ckuvClass } &&
                            ctor.parameterTypes.any { it == Int::class.javaPrimitiveType }
                    }.apply { isAccessible = true }
                    val folderArgIdx = clbuCtor.parameterTypes.indexOfFirst { it == ckuvClass }
                    val intFields = clbuClass.declaredFields.filter {
                        !Modifier.isStatic(it.modifiers) &&
                            it.type == Int::class.javaPrimitiveType &&
                            it.name != "\$cid"
                    }.onEach { it.isAccessible = true }
                    if (folderArgIdx >= 0 && intFields.isNotEmpty()) {
                        module.hook(clbuCtor)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept { chain ->
                                val res = chain.proceed()
                                runCatching {
                                    val thisObj = chain.thisObject ?: return@runCatching
                                    val ckuvArg = chain.getArg(folderArgIdx) ?: return@runCatching
                                    val gtak = ckuvFieldB.get(ckuvArg) ?: return@runCatching
                                    val gtakId = gtakIdField.get(gtak) as? String ?: return@runCatching
                                    val customId = customProjectDrawableById[gtakId]
                                    if (customId != null && customId != 0) {
                                        val iconField = if (intFields.size == 1) {
                                            intFields[0]
                                        } else {
                                            intFields.firstOrNull { it.getInt(thisObj) >= 0x01000000 } ?: intFields[0]
                                        }
                                        iconField.setInt(thisObj, customId)
                                    }
                                }
                                res
                            }
                        xlog(Log.INFO, "Installed ${clbuClass.name} native icon ID override hook (folderArg=$folderArgIdx, intFields=${intFields.size})")
                    }
                }.onFailure { t ->
                    xlog(Log.WARN, "Folder row icon override hook skipped: ${t.message}")
                }
            }

            if (map.listItemColorsClass.isNotEmpty() &&
                map.listItemComposableClass.isNotEmpty() &&
                map.listItemComposableMethod.isNotEmpty()
            ) {
                runCatching {
                    val bncsClass = Class.forName(map.listItemColorsClass, false, cl)
                    val bndoClass = Class.forName(map.listItemComposableClass, false, cl)
                    val bndoMethod = bndoClass.declaredMethods.first { m ->
                        Modifier.isStatic(m.modifiers) &&
                            m.name == map.listItemComposableMethod &&
                            m.parameterCount == 11 &&
                            m.parameterTypes[2] == Boolean::class.javaPrimitiveType &&
                            m.parameterTypes[3] == java.lang.Boolean::class.java &&
                            m.parameterTypes[4] == bncsClass
                    }.apply { isAccessible = true }

                    val bncsCopySelectedBgMethod = bncsClass.declaredMethods.firstOrNull { m ->
                        Modifier.isStatic(m.modifiers) &&
                            m.parameterCount == 3 &&
                            m.parameterTypes[0] == bncsClass &&
                            m.parameterTypes[1] == Long::class.javaPrimitiveType &&
                            m.parameterTypes[2] == Int::class.javaPrimitiveType &&
                            m.returnType == bncsClass
                    }?.apply { isAccessible = true }

                    val bncsLongFields = bncsClass.declaredFields
                        .filter { !Modifier.isStatic(it.modifiers) && it.type == Long::class.javaPrimitiveType }
                        .sortedBy { it.name }
                        .onEach { it.isAccessible = true }
                    val bncsSelectedBgField = bncsLongFields.getOrNull(4)
                    val bncsSelectedFgFields = listOfNotNull(
                        bncsLongFields.getOrNull(5),
                        bncsLongFields.getOrNull(6),
                        bncsLongFields.getOrNull(7),
                    )

                    val modifierIface = bndoMethod.parameterTypes[1]
                    val modifierCompanion = modifierIface.declaredFields
                        .firstOrNull { Modifier.isStatic(it.modifiers) && modifierIface.isAssignableFrom(it.type) }
                        ?.apply { isAccessible = true }
                        ?.get(null)
                    val modifierPaddingMethod = if (map.modifierPaddingClass.isNotEmpty() && map.modifierPaddingMethod.isNotEmpty()) {
                        runCatching {
                            val padCls = Class.forName(map.modifierPaddingClass, false, cl)
                            padCls.declaredMethods.firstOrNull { pm ->
                                Modifier.isStatic(pm.modifiers) &&
                                    pm.name == map.modifierPaddingMethod &&
                                    pm.parameterCount == 5 &&
                                    pm.parameterTypes[0] == modifierIface &&
                                    pm.parameterTypes[1] == Float::class.javaPrimitiveType
                            }?.apply { isAccessible = true }
                        }.getOrNull()
                    } else {
                        null
                    }
                    projectChatPaddingActive = modifierPaddingMethod != null

                    module.hook(bndoMethod)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            val itemData = chain.getArg(0) ?: return@intercept chain.proceed()
                            val titleField = listItemTitleFieldCache.getOrPut(itemData.javaClass) {
                                itemData.javaClass.declaredFields.first {
                                    !Modifier.isStatic(it.modifiers) && it.type == String::class.java
                                }.apply { isAccessible = true }
                            }
                            val title = (runCatching { titleField.get(itemData) as? String }.getOrNull()).orEmpty()
                            val isProjectChatRow = title.startsWith(PROJECT_CHAT_MARKER) ||
                                title.startsWith(PROJECT_CHAT_INDENT)
                            val isSelected = (chain.getArg(3) as? java.lang.Boolean) == java.lang.Boolean.TRUE
                            val isHighlightedProjectFolder = isSelected && highlightedProjectLabels.contains(title)
                            val shouldIndentPill = isProjectChatRow && modifierPaddingMethod != null
                            val shouldTintPill = isSelected && (isProjectChatRow || isHighlightedProjectFolder)
                            if (!shouldIndentPill && !shouldTintPill) {
                                return@intercept chain.proceed()
                            }

                            var newModifier = chain.getArg(1)
                            var newBncs = chain.getArg(4)
                            var newDefaultMask = (chain.getArg(10) as? Int) ?: 0
                            var modified = false

                            if (shouldIndentPill) {
                                val baseModifier = if ((newDefaultMask and 2) != 0 || newModifier == null) {
                                    modifierCompanion
                                } else {
                                    newModifier
                                }
                                val alreadyPadded = baseModifier != null && paddedChatModifiers.contains(baseModifier)
                                val padded = if (baseModifier != null && !alreadyPadded) {
                                    runCatching {
                                        modifierPaddingMethod!!.invoke(
                                            null,
                                            baseModifier,
                                            PROJECT_CHAT_START_PADDING_DP,
                                            0.0f,
                                            0.0f,
                                            0.0f,
                                        )
                                    }.getOrNull()
                                } else {
                                    null
                                }
                                if (padded != null) {
                                    paddedChatModifiers.add(padded)
                                    newModifier = padded
                                    newDefaultMask = newDefaultMask and 2.inv()
                                    modified = true
                                }
                            }

                            if (shouldTintPill && newBncs != null) {
                                val isDark = ((appContext?.resources?.configuration?.uiMode
                                    ?: android.content.res.Configuration.UI_MODE_NIGHT_YES) and
                                    android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                                    android.content.res.Configuration.UI_MODE_NIGHT_YES
                                val pillColorLong = if (isDark) COMPOSE_BLUE_PILL_DARK_LONG else COMPOSE_BLUE_PILL_LIGHT_LONG
                                val pillFgLong = if (isDark) COMPOSE_BLUE_PILL_DARK_FG_LONG else COMPOSE_BLUE_PILL_LIGHT_FG_LONG
                                val tintedBncs = runCatching {
                                    val copy = if (bncsCopySelectedBgMethod != null) {
                                        bncsCopySelectedBgMethod.invoke(null, newBncs, pillColorLong, 8175)
                                    } else if (bncsSelectedBgField != null) {
                                        shallowClone(newBncs).also { cloned ->
                                            bncsSelectedBgField.setLong(cloned, pillColorLong)
                                        }
                                    } else {
                                        null
                                    }
                                    copy?.also { c ->
                                        for (fgField in bncsSelectedFgFields) {
                                            fgField.setLong(c, pillFgLong)
                                        }
                                    }
                                }.getOrNull()
                                if (tintedBncs != null) {
                                    newBncs = tintedBncs
                                    newDefaultMask = newDefaultMask and 16.inv()
                                    modified = true
                                }
                            }

                            if (!modified) {
                                return@intercept chain.proceed()
                            }
                            val newArgs = Array(11) { idx ->
                                when (idx) {
                                    1 -> newModifier
                                    4 -> newBncs
                                    10 -> newDefaultMask
                                    else -> chain.getArg(idx)
                                }
                            }
                            chain.proceed(newArgs)
                        }
                    xlog(
                        Log.INFO,
                        "Installed ${bndoClass.name}.${bndoMethod.name} Google Blue oval pill hook (chatIndent=$projectChatPaddingActive)",
                    )
                }.onFailure { t ->
                    xlog(Log.WARN, "Google Blue oval pill hook skipped: ${t.message}")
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
                            val cleanTitle = rawTitle.trimStart('\u200B', '\u00A0', ' ').trim()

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
                composeActionInvokeMethod = ckvkInvoke
                latestGtglClass = gtglClass
                composeRenameEnum = ckpgClass.enumConstants?.firstOrNull {
                    val n = (it as? Enum<*>)?.name ?: it.toString()
                    n.contains("RENAME", ignoreCase = true)
                }
                module.hook(ckvkInvoke)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        latestComposeActionHandler = chain.thisObject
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
                            val cleanTitle = rawTitle.trimStart('\u200B', '\u00A0', ' ').trim()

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
                            val isDeleteAction = (ckpgArg as? Enum<*>)?.name == "DELETE" ||
                                ckpgArg.toString().contains("DELETE")
                            if (projectsActive && isDeleteAction) {
                                val normId = ProjectStoreState.normalizeConvId(realId)
                                val matchedForDel = knownThreadsByConvId[normId]
                                    ?: knownThreadsByTitle[cleanTitle.lowercase(Locale.US)]
                                if (matchedForDel != null) {
                                    pendingDeleteCandidate = PendingDeleteCandidate(
                                        normConvId = matchedForDel.normConvId.ifEmpty { normId },
                                        rawThreadId = realId,
                                        title = cleanTitle,
                                        requestedAtMs = android.os.SystemClock.uptimeMillis(),
                                    )
                                } else {
                                    mainHandler.post {
                                        onRemoveThreadFromProject?.invoke(realId, cleanTitle)
                                    }
                                }
                            }
                            if (rawE.startsWith("gxu_item::")) {
                                val matched = syntheticChatTargets[rawE]?.matchedGtgl
                                    ?: knownThreadsByConvId[ProjectStoreState.normalizeConvId(realId)]?.gtgl
                                    ?: knownThreadsByTitle[cleanTitle.lowercase(Locale.US)]?.gtgl
                                if (matched != null) {
                                    return@intercept chain.proceed(arrayOf(ckpgArg, matched))
                                }
                                if (isDeleteAction) {
                                    return@intercept hvudUnit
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
            val ckpwVmGetter = ckpwClass.declaredMethods.firstOrNull { pm ->
                !Modifier.isStatic(pm.modifiers) &&
                    pm.parameterCount == 0 &&
                    pm.returnType.name.endsWith("ThreadsActionsBottomSheetViewModel")
            }?.apply { isAccessible = true }
            latestGtglClass = gtglClass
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

                runCatching {
                    ckpwVmGetter?.invoke(ckpw)?.let { vm ->
                        latestThreadsActionsVmRef = WeakReference(vm)
                    }
                }

                val gtgl = ckpwConvField.get(ckpw)
                val rawE = if (gtgl != null) (gtglIdField.get(gtgl) as? String).orEmpty() else ""
                val rawTitle = if (gtgl != null) (gtglTitleField.get(gtgl) as? String).orEmpty() else ""
                val parsedId = if (rawE.startsWith("gxu_item::")) {
                    rawE.split("::").getOrNull(2).orEmpty()
                } else {
                    rawE
                }
                val parsedTitle = rawTitle.trimStart('\u200B', '\u00A0', ' ').trim()
                val rawId = parsedId.ifEmpty { latestSheetRawId }
                val title = parsedTitle.ifEmpty { latestSheetCleanTitle }
                if (rawId.isEmpty() && title.isEmpty()) return

                val pendingAutoConv = pendingSheetAutoClickRenameForConvId
                if (pendingAutoConv != null && System.currentTimeMillis() - pendingSheetAutoClickRenameAtMs < 6_000L) {
                    val curNorm = ProjectStoreState.normalizeConvId(rawId)
                    if (curNorm == pendingAutoConv || pendingAutoConv.isEmpty()) {
                        pendingSheetAutoClickRenameForConvId = null
                        rootView.alpha = 0f
                        val renameBtn = findViewByTextInTree(rootView, setOf("rename", "重命名"))
                        if (renameBtn != null) {
                            xlog(Log.INFO, "Auto-clicking native Rename button in thread sheet for $curNorm")
                            rootView.post {
                                runCatching { renameBtn.performClick() }
                            }
                            return
                        }
                    }
                }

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
                val deleteBtnId = resolveResId(
                    ctx,
                    "id",
                    "assistant_robin_threads_actions_delete_button",
                    "assistant_robin_threads_actions_delete_thread_button",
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
                        val parentGroup = moveBtn.parent as? android.view.ViewGroup
                        if (parentGroup != null) {
                            val aiTag = "gxu_ai_rename_sheet_btn"
                            val existingAiView = parentGroup.findViewWithTag<android.widget.TextView>(aiTag)
                            if (pair.first.hasValidAutoRename) {
                                val density = ctx.resources.displayMetrics.density
                                val iconGapPx = runCatching {
                                    val m = moveBtn.javaClass.methods.firstOrNull {
                                        it.name == "getIconPadding" && it.parameterCount == 0
                                    }
                                    (m?.invoke(moveBtn) as? Int)?.takeIf { it > 0 }
                                }.getOrNull() ?: moveBtn.compoundDrawablePadding.takeIf { it > 0 }
                                    ?: (20f * density).toInt()
                                val iconSizePx = (24f * density).toInt()
                                val sparkDr = ProjectIconCatalog.createDrawable(ctx, "sparkle", sizeDp = 24f).apply {
                                    setTint(moveBtn.currentTextColor)
                                    setBounds(0, 0, iconSizePx, iconSizePx)
                                }
                                val aiRow = existingAiView ?: android.widget.TextView(ctx).apply {
                                    tag = aiTag
                                    isClickable = true
                                    isFocusable = true
                                    elevation = 0f
                                    stateListAnimator = null
                                    gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.START
                                    setTextColor(moveBtn.textColors)
                                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, moveBtn.textSize)
                                    typeface = moveBtn.typeface
                                    minHeight = moveBtn.minHeight.takeIf { it > 0 } ?: (48f * density).toInt()
                                    minimumHeight = moveBtn.minimumHeight.takeIf { it > 0 } ?: (48f * density).toInt()
                                    setPaddingRelative(
                                        moveBtn.paddingStart,
                                        moveBtn.paddingTop,
                                        moveBtn.paddingEnd,
                                        moveBtn.paddingBottom,
                                    )
                                    val tv = android.util.TypedValue()
                                    if (ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
                                        setBackgroundResource(tv.resourceId)
                                    } else {
                                        background = null
                                    }
                                    val lp = moveBtn.layoutParams
                                    layoutParams = if (lp is android.view.ViewGroup.MarginLayoutParams) {
                                        android.widget.LinearLayout.LayoutParams(lp.width, lp.height).apply {
                                            setMargins(lp.leftMargin, lp.topMargin, lp.rightMargin, lp.bottomMargin)
                                        }
                                    } else {
                                        android.widget.LinearLayout.LayoutParams(
                                            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                                            lp?.height ?: android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                                        )
                                    }
                                    val renameIdx = (0 until parentGroup.childCount).firstOrNull { i ->
                                        val child = parentGroup.getChildAt(i)
                                        child is android.widget.TextView &&
                                            child.text?.toString()?.trim()?.equals("Rename", ignoreCase = true) == true
                                    }
                                    val insertIdx = if (renameIdx != null) {
                                        (renameIdx + 1).coerceAtMost(parentGroup.childCount)
                                    } else {
                                        parentGroup.indexOfChild(moveBtn).coerceAtLeast(0)
                                    }
                                    parentGroup.addView(this, insertIdx)
                                }
                                aiRow.visibility = View.VISIBLE
                                aiRow.text = "AI Rename"
                                aiRow.compoundDrawablePadding = iconGapPx
                                aiRow.setCompoundDrawablesRelative(sparkDr, null, null, null)
                                aiRow.setOnClickListener {
                                    runCatching { ckppDismiss.invoke(frag) }
                                    mainHandler.postDelayed({
                                        onAiRenameThreadRequested?.invoke(rawId, title)
                                    }, 100L)
                                }
                            } else {
                                existingAiView?.visibility = View.GONE
                            }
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

                if (assigned != null && deleteBtnId != 0) {
                    rootView.findViewById<android.widget.Button>(deleteBtnId)?.let { deleteBtn ->
                        val normId = ProjectStoreState.normalizeConvId(rawId)
                        val isKnownInRecents =
                            (normId.isNotEmpty() && knownThreadsByConvId.containsKey(normId)) ||
                                (title.isNotEmpty() && knownThreadsByTitle.containsKey(title.lowercase(Locale.US)))
                        if (!isKnownInRecents) {
                            // Ghost conversation already deleted on server: enable button & remove from local Project store
                            deleteBtn.visibility = View.VISIBLE
                            deleteBtn.isEnabled = true
                            deleteBtn.setOnClickListener {
                                runCatching { ckppDismiss.invoke(frag) }
                                mainHandler.post {
                                    onRemoveThreadFromProject?.invoke(rawId, title)
                                }
                            }
                        } else if (deleteBtn.getTag(DELETE_BTN_WRAPPED_TAG) != true) {
                            val origListener = runCatching {
                                val getLi = View::class.java.getDeclaredMethod("getListenerInfo").apply { isAccessible = true }
                                val li = getLi.invoke(deleteBtn)
                                val f = li?.javaClass?.getDeclaredField("mOnClickListener")?.apply { isAccessible = true }
                                f?.get(li) as? View.OnClickListener
                            }.getOrNull()
                            if (origListener != null) {
                                deleteBtn.setTag(DELETE_BTN_WRAPPED_TAG, true)
                                deleteBtn.setOnClickListener { v ->
                                    val matchedForDel = knownThreadsByConvId[normId]
                                        ?: knownThreadsByTitle[title.lowercase(Locale.US)]
                                    pendingDeleteCandidate = PendingDeleteCandidate(
                                        normConvId = matchedForDel?.normConvId?.ifEmpty { normId } ?: normId,
                                        rawThreadId = rawId,
                                        title = title,
                                        requestedAtMs = android.os.SystemClock.uptimeMillis(),
                                    )
                                    origListener.onClick(v)
                                }
                            }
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

    private fun findViewByTextInTree(root: View, lowerTexts: Set<String>): View? {
        val queue = ArrayDeque<View>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val v = queue.removeFirst()
            if (v is android.widget.TextView) {
                val t = v.text?.toString()?.trim()?.lowercase(Locale.US).orEmpty()
                if (t in lowerTexts) return v
            }
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) queue.add(v.getChildAt(i))
            }
        }
        return null
    }

    private fun installDialogRenameHook(module: XposedModule) {
        if (dialogRenameInstalled.get()) return
        runCatching {
            val showMethod = android.app.Dialog::class.java.getDeclaredMethod("show")
            module.hook(showMethod)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val res = chain.proceed()
                    val targetTitle = pendingNativeDialogRenameTitle
                    if (targetTitle != null && System.currentTimeMillis() - pendingNativeDialogRenameAtMs < 8_000L) {
                        val dialog = chain.thisObject as? android.app.Dialog
                        val decor = dialog?.window?.decorView
                        if (dialog != null && decor != null) {
                            fun tryFillAndSubmit(attempt: Int) {
                                val titleNow = pendingNativeDialogRenameTitle ?: return
                                if (!dialog.isShowing) return
                                val editText = findEditTextInTree(decor)
                                val confirmBtn = findViewByTextInTree(
                                    decor,
                                    setOf("rename", "save", "ok", "confirm", "重命名", "保存", "确定"),
                                ) ?: (dialog as? android.app.AlertDialog)?.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
                                if (editText != null && confirmBtn != null) {
                                    pendingNativeDialogRenameTitle = null
                                    runCatching {
                                        dialog.window?.setDimAmount(0f)
                                        decor.alpha = 0f
                                    }
                                    runCatching {
                                        editText.setText(titleNow)
                                        editText.setSelection(titleNow.length)
                                    }
                                    mainHandler.postDelayed({
                                        runCatching {
                                            confirmBtn.isEnabled = true
                                            confirmBtn.performClick()
                                            xlog(Log.INFO, "Auto-submitted native Rename dialog -> \"$titleNow\"")
                                        }.onFailure { t ->
                                            xlog(Log.WARN, "Native Rename dialog confirm click failed: ${t.message}")
                                        }
                                    }, 90L)
                                } else if (attempt < 5) {
                                    mainHandler.postDelayed({ tryFillAndSubmit(attempt + 1) }, 70L)
                                }
                            }
                            decor.post { tryFillAndSubmit(0) }
                        }
                    }
                    res
                }
            dialogRenameInstalled.set(true)
            xlog(Log.INFO, "Installed Dialog.show() native auto-rename hook")
        }.onFailure { t ->
            xlog(Log.WARN, "Dialog.show() hook skipped: ${t.message}")
        }
    }

    private fun findEditTextInTree(root: View): EditText? {
        val queue = ArrayDeque<View>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val v = queue.removeFirst()
            if (v is EditText) return v
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) queue.add(v.getChildAt(i))
            }
        }
        return null
    }

    private fun installAutoHighHooks(module: XposedModule, cl: ClassLoader, map: RobinHookMap) {
        if (map.autoHighCoroutineClass.isEmpty() || map.modeSelectorDataClass.isEmpty() ||
            map.thinkingUiModelClass.isEmpty() || map.thinkingOptionClass.isEmpty() ||
            map.thinkingSelectCoroutineClass.isEmpty() || map.coroutinesLaunchClass.isEmpty()
        ) {
            xlog(Log.WARN, "Native Auto High hook skipped: incomplete DexKit map")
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

            // Capture live ModeSelectorViewModel instance and register restore invoker
            convModelRestoreInvoker = { vm, modeId, variantId ->
                val scope = modeVmScopeField.get(vm)
                val dispatcher = modeVmDispatcherField.get(vm)
                val block = bdntCtor.newInstance(vm, variantId, modeId, null)
                launchMethod.invoke(null, scope, dispatcher, 0, block, 2)
            }
            runCatching {
                vmCtor.isAccessible = true
                module.hook(vmCtor)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val res = chain.proceed()
                        chain.thisObject?.let { vm ->
                            lastModeSelectorVmRef = java.lang.ref.WeakReference(vm)
                        }
                        res
                    }
            }

            // Hook Model Repository set-model method: akhj.g(int modeId, boolean isExplicit, String variantId, Continuation)
            // This captures ALL model switches (Neon / Carbon / Pro / Flash) AND thinking-level switches!
            runCatching {
                val modelRepoClass = vmCtor.parameterTypes[3]
                val setModeMethod = modelRepoClass.declaredMethods.firstOrNull { m ->
                    !Modifier.isStatic(m.modifiers) &&
                        m.parameterCount == 4 &&
                        m.parameterTypes[0] == Int::class.javaPrimitiveType &&
                        m.parameterTypes[1] == Boolean::class.javaPrimitiveType &&
                        m.parameterTypes[2] == String::class.java
                }?.apply { isAccessible = true }
                if (setModeMethod != null) {
                    module.hook(setModeMethod)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            runCatching {
                                val modeId = (chain.getArg(0) as? Int) ?: -1
                                val isExplicit = (chain.getArg(1) as? Boolean) ?: false
                                val variantId = (chain.getArg(2) as? String).orEmpty()
                                if (modeId > 0) {
                                    lastKnownModelId = modeId
                                    lastKnownVariantId = variantId
                                    val convId = activeConvId
                                    val ctx = appContext
                                    if (isExplicit && !internalModelSwitchInFlight.get() && ctx != null && convId.isNotBlank()) {
                                        CompanionBridge.saveConvModel(ctx, convId, modeId, variantId)
                                        lastRestoredModelConvId = convId
                                        xlog(Log.INFO, "NativeConvModel: saved conv=$convId -> modeId=$modeId variant='$variantId' (via ${modelRepoClass.name}.${setModeMethod.name})")
                                    }
                                }
                            }
                            chain.proceed()
                        }
                    xlog(Log.INFO, "Installed NativeConvModel repo hook (${modelRepoClass.name}.${setModeMethod.name})")
                }
            }.onFailure { e ->
                xlog(Log.WARN, "NativeConvModel repo hook skipped: ${e.message}")
            }

            // Also keep bero.<init> hook as secondary capture for explicit thinking-level picks
            module.hook(bdntCtor)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val res = chain.proceed()
                    runCatching {
                        if (!internalModelSwitchInFlight.get()) {
                            val convId = activeConvId
                            val ctx = appContext
                            val variantId = (chain.getArg(1) as? String).orEmpty()
                            val modeId = (chain.getArg(2) as? Int) ?: -1
                            if (ctx != null && convId.isNotBlank() && modeId > 0) {
                                lastKnownModelId = modeId
                                lastKnownVariantId = variantId
                                CompanionBridge.saveConvModel(ctx, convId, modeId, variantId)
                                lastRestoredModelConvId = convId
                                xlog(Log.INFO, "NativeConvModel: saved conv=$convId -> modeId=$modeId variant='$variantId'")
                            }
                        }
                    }
                    res
                }

            module.hook(invokeSuspend)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val bdnm = chain.proceed() ?: return@intercept null
                    runCatching {
                        val settings = ensureFreshCache()?.first ?: return@runCatching
                        if (!settings.enabled) return@runCatching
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
                        val selectedOpt = bdsuSelectedField.get(bdsu)
                        val curId = if (selectedOpt != null) bdstIdField.getInt(selectedOpt) else -1
                        val curRouting = if (selectedOpt != null) (bdstRoutingField.get(selectedOpt) as? String).orEmpty() else ""
                        val curTitle = if (selectedOpt != null) (bdstTitleField.get(selectedOpt) as? String)?.trim().orEmpty() else ""
                        val modeVm = bdnpVmField.get(thisBdnp) ?: return@runCatching
                        lastModeSelectorVmRef = java.lang.ref.WeakReference(modeVm)
                        if (curId > 0) {
                            lastKnownModelId = curId
                            lastKnownVariantId = curRouting
                        }

                        // 1. Per-conversation model restore (Neon vs Carbon) before Auto High runs
                        val convId = activeConvId
                        if (convId.isNotBlank() && triggerConvModelRestore(convId, explicitVm = modeVm)) {
                            return@runCatching
                        }

                        val targetLevel = settings.normalizedThinkingLevel
                        if (targetLevel == CompanionSettings.LEVEL_OFF) return@runCatching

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

                        val targetId = bdstIdField.getInt(targetOpt)
                        val routingVariantId = (bdstRoutingField.get(targetOpt) as? String).orEmpty()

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
                                internalModelSwitchInFlight.set(true)
                                try {
                                    val scope = modeVmScopeField.get(modeVm)
                                    val dispatcher = modeVmDispatcherField.get(modeVm)
                                    val block = bdntCtor.newInstance(modeVm, routingVariantId, targetId, null)
                                    launchMethod.invoke(null, scope, dispatcher, 0, block, 2)
                                    xlog(Log.INFO, "NativeAutoThinking: silently switched '$curTitle' -> '$targetLevel' ($scopeKey)")
                                } catch (e: Throwable) {
                                    xlog(Log.WARN, "NativeAutoThinking invoke failed: ${e.message}")
                                } finally {
                                    internalModelSwitchInFlight.set(false)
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
                            val nowMs = System.currentTimeMillis()
                            val snap = QuotaSnapshot(
                                tier = tier,
                                fiveHour = fiveHour,
                                weekly = weekly,
                                fetchedAtMs = nowMs,
                                source = "native_viewmodel",
                            )
                            val current = lastAcceptedQuota ?: appContext?.let { CompanionBridge.loadQuota(it) }
                            if (!QuotaSnapshot.shouldAcceptUpdate(current, snap)) {
                                xlog(
                                    Log.DEBUG,
                                    "Ignored stale UsageLimitsViewModel rollback: tier=$tier 5h=${fiveHour?.usedPct}% (current=${current?.fiveHour?.usedPct}%) 7d=${weekly?.usedPct}% (current=${current?.weekly?.usedPct}%)",
                                )
                            } else if (snap.isEquivalentTo(lastAcceptedQuota) && nowMs - lastQuotaBroadcastAtMs < 5 * 60_000L) {
                                // Same values emitted by 60s countdown ticker; skip redundant save/broadcast
                            } else {
                                lastAcceptedQuota = snap
                                lastQuotaBroadcastAtMs = nowMs
                                appContext?.let { CompanionBridge.saveQuota(it, snap) }
                                xlog(
                                    Log.INFO,
                                    "Captured UsageLimitsViewModel quota: tier=$tier 5h=${fiveHour?.usedPct}% 7d=${weekly?.usedPct}%",
                                )
                                mainHandler.post { onQuotaCaptured?.invoke(snap) }
                            }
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
                                if (latestThreadsActionsProvider == null) {
                                    vmMap.entries.firstOrNull { (k, _) ->
                                        k?.toString()?.endsWith("ThreadsActionsBottomSheetViewModel") == true
                                    }?.value?.let { taProv ->
                                        latestThreadsActionsProvider = taProv
                                        xlog(Log.INFO, "Captured Hilt ThreadsActionsBottomSheetViewModel provider")
                                    }
                                }
                                val provider = vmMap[USAGE_LIMITS_VM_CLASS] ?: return@runCatching
                                val isNewProvider = latestUsageLimitsProvider !== provider
                                latestUsageLimitsProvider = provider
                                if (isNewProvider) {
                                    cachedProviderOwner = null
                                    cachedProviderVm = null
                                    val nowMs = System.currentTimeMillis()
                                    val shouldSchedule = nowMs - lastQuotaRefreshAtMs > 45_000L &&
                                        nowMs - lastProviderScheduleAtMs > 10_000L
                                    if (shouldSchedule) {
                                        lastProviderScheduleAtMs = nowMs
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

    private fun installMentionsHooks(module: XposedModule, cl: ClassLoader, map: RobinHookMap) {
        if (map.mentionCoordinatorClass.isEmpty() ||
            map.mentionCoordinatorAttachMethod.isEmpty() ||
            map.mentionCoordinatorSelectMethod.isEmpty() ||
            map.mentionCoordinatorGetVmMethod.isEmpty() ||
            map.mentionDataClass.isEmpty() ||
            map.rawMentionsDataClass.isEmpty() ||
            map.mentionsLoadedClass.isEmpty()
        ) {
            xlog(Log.WARN, "Native mentions hook skipped: incomplete DexKit map")
            return
        }
        runCatching {
            val coordClass = Class.forName(map.mentionCoordinatorClass, false, cl)
            val vmClass = Class.forName(INPUT_MENTIONS_VM_CLASS, false, cl)
            val mentionDataClass = Class.forName(map.mentionDataClass, false, cl)
            val rawMentionsDataClass = Class.forName(map.rawMentionsDataClass, false, cl)
            val mentionsLoadedClass = Class.forName(map.mentionsLoadedClass, false, cl)
            val attachmentTypeClass = Class.forName(MENTION_ATTACHMENT_TYPE_CLASS, false, cl)
            val taggedMentionClass = Class.forName(TAGGED_INPUT_MENTION_CLASS, false, cl)
            val tagSymbolClass = Class.forName(TAG_SYMBOL_CLASS, false, cl)
            val mentionsCacheClass = map.mentionsCacheClass.takeIf { it.isNotEmpty() }?.let {
                runCatching { Class.forName(it, false, cl) }.getOrNull()
            }

            val selectMethod = (
                runCatching {
                    coordClass.getDeclaredMethod(
                        map.mentionCoordinatorSelectMethod,
                        mentionDataClass,
                        attachmentTypeClass,
                        Int::class.javaPrimitiveType,
                    )
                }.getOrNull()
                    ?: coordClass.getDeclaredMethod(
                        map.mentionCoordinatorSelectMethod,
                        mentionDataClass,
                        attachmentTypeClass,
                    )
                ).apply { isAccessible = true }

            val getVmMethod = coordClass.getDeclaredMethod(map.mentionCoordinatorGetVmMethod)
                .apply { isAccessible = true }

            val attachMethod = coordClass.declaredMethods.first { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.name == map.mentionCoordinatorAttachMethod &&
                    m.parameterTypes.any { it.name == MENTION_SURFACE_CLASS }
            }.apply { isAccessible = true }

            val controllerField = coordClass.declaredFields.first { f ->
                !Modifier.isStatic(f.modifiers) &&
                    f.type.declaredMethods.any { m ->
                        (m.parameterCount == 2 || (m.parameterCount == 3 && m.parameterTypes[2] == Int::class.javaPrimitiveType)) &&
                            m.parameterTypes[0] == mentionDataClass &&
                            m.parameterTypes[1] == attachmentTypeClass
                    }
            }.apply { isAccessible = true }

            val controllerGetMentionsMethod = controllerField.type.declaredMethods.first { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.parameterCount == 0 &&
                    m.returnType == List::class.java
            }.apply { isAccessible = true }

            val mentionDataStrFields = mentionDataClass.instanceFieldsOfType(String::class.java)
            val mentionDataListFields = mentionDataClass.instanceFieldsOfType(List::class.java)
            val mentionDataObjFields = mentionDataClass.declaredFields.filter { f ->
                !Modifier.isStatic(f.modifiers) &&
                    !f.type.isPrimitive &&
                    f.type != String::class.java &&
                    f.type != List::class.java &&
                    f.type != Set::class.java &&
                    f.type != Integer::class.java
            }.onEach { it.isAccessible = true }

            val rawMentionsListFields = rawMentionsDataClass.instanceFieldsOfType(List::class.java)
            val loadedRawDataField = mentionsLoadedClass.instanceFieldsOfType(rawMentionsDataClass).first()

            val vmCacheField = mentionsCacheClass?.let { c ->
                vmClass.instanceFieldsOfType(c).firstOrNull()
            }
            val cacheRefreshMethod = mentionsCacheClass?.declaredMethods?.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.parameterCount == 0 &&
                    m.returnType == Void.TYPE
            }?.apply { isAccessible = true }

            val taggedMentionStrFields = taggedMentionClass.instanceFieldsOfType(String::class.java)
            val tagSymbolEnums = tagSymbolClass.enumConstants ?: error("TagSymbol has no enum constants")
            val tagSymbolCharField = tagSymbolClass.declaredFields.firstOrNull {
                !Modifier.isStatic(it.modifiers) && it.type == Char::class.javaPrimitiveType
            }?.apply { isAccessible = true }
            val tagSymbolAt = tagSymbolEnums.firstOrNull { c ->
                tagSymbolCharField != null && runCatching { tagSymbolCharField.getChar(c) == '@' }.getOrDefault(false)
            } ?: tagSymbolEnums[0]

            val bridge = MentionNativeBridge(
                coordClass = coordClass,
                selectMethod = selectMethod,
                getVmMethod = getVmMethod,
                controllerField = controllerField,
                controllerGetMentionsMethod = controllerGetMentionsMethod,
                mentionDataClass = mentionDataClass,
                mentionDataStrFields = mentionDataStrFields,
                mentionDataListFields = mentionDataListFields,
                mentionDataObjFields = mentionDataObjFields,
                rawMentionsDataClass = rawMentionsDataClass,
                rawMentionsListFields = rawMentionsListFields,
                mentionsLoadedClass = mentionsLoadedClass,
                loadedRawDataField = loadedRawDataField,
                mentionsCacheClass = mentionsCacheClass,
                vmCacheField = vmCacheField,
                cacheRefreshMethod = cacheRefreshMethod,
                attachmentTypeClass = attachmentTypeClass,
                taggedMentionClass = taggedMentionClass,
                taggedMentionStrFields = taggedMentionStrFields,
                tagSymbolClass = tagSymbolClass,
                tagSymbolAt = tagSymbolAt,
            )
            mentionBridge = bridge

            val loadedCtor = mentionsLoadedClass.declaredConstructors.firstOrNull { ctor ->
                ctor.parameterCount == 1 && ctor.parameterTypes[0] == rawMentionsDataClass
            }?.apply { isAccessible = true }
            if (loadedCtor != null) {
                module.hook(loadedCtor)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val res = chain.proceed()
                        runCatching {
                            val rawData = chain.getArg(0) ?: return@runCatching
                            val items = extractMentionItemsFromRawData(rawData, bridge)
                            if (items.isNotEmpty()) {
                                updateCachedMentionItems(items, source = "Loaded.<init>")
                            }
                        }
                        res
                    }
            }

            module.hook(attachMethod)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val res = chain.proceed()
                    runCatching {
                        val coord = chain.thisObject ?: return@runCatching
                        val isNew = registerMentionCoordinator(coord)
                        val ed = extractEditTextFromCoordinator(coord, bridge)
                        if (ed != null) {
                            latestMentionEditTextRef = WeakReference(ed)
                        }
                        if (isNew) {
                            xlog(
                                Log.INFO,
                                "Captured live MentionCoordinator (${coord.javaClass.name}) editText=${ed != null}",
                            )
                        }
                        if (getValidCachedMentionItems().isEmpty()) {
                            mainHandler.postDelayed({ warmUpMentionsIfNeeded() }, 450L)
                        }
                    }
                    res
                }

            mentionsInstalled.set(true)
            isMentionsHookActive = true
            xlog(
                Log.INFO,
                "Installed native @ mentions hook (${coordClass.name}.${attachMethod.name} / ${selectMethod.name}, data=${mentionDataClass.name}, loadedHook=${loadedCtor != null})",
            )
        }.onFailure { t ->
            xlog(Log.WARN, "Native @ mentions hook unavailable: ${t.message}", t)
        }
    }

    private fun extractEditTextFromCoordinator(coord: Any, bridge: MentionNativeBridge): EditText? {
        val ctrl = runCatching { bridge.controllerField.get(coord) }.getOrNull()
        if (ctrl != null) {
            findEditTextFieldValue(ctrl)?.let { return it }
            val watcher = findMentionWatcher(ctrl)
            if (watcher != null) {
                findEditTextFieldValue(watcher)?.let { return it }
                // Check 1-hop wrapper (e.g., Lcafg; wrapping RobinTextInputEditText)
                for (f in watcher.javaClass.declaredFields) {
                    if (Modifier.isStatic(f.modifiers) || f.type.isPrimitive) continue
                    val inner = runCatching { f.apply { isAccessible = true }.get(watcher) }.getOrNull() ?: continue
                    findEditTextFieldValue(inner)?.let { return it }
                }
            }
        }
        for (f in coord.javaClass.declaredFields) {
            if (Modifier.isStatic(f.modifiers) || f.type.isPrimitive) continue
            val inner = runCatching { f.apply { isAccessible = true }.get(coord) }.getOrNull() ?: continue
            if (inner is EditText) return inner
            findEditTextFieldValue(inner)?.let { return it }
        }
        return null
    }

    private fun findEditTextFieldValue(obj: Any): EditText? {
        var cur: Class<*>? = obj.javaClass
        while (cur != null && cur != Any::class.java) {
            for (f in cur.declaredFields) {
                if (Modifier.isStatic(f.modifiers)) continue
                if (EditText::class.java.isAssignableFrom(f.type)) {
                    val v = runCatching { f.apply { isAccessible = true }.get(obj) as? EditText }.getOrNull()
                    if (v != null) return v
                }
            }
            cur = cur.superclass
        }
        return null
    }

    private fun findMentionWatcher(ctrl: Any): Any? {
        if (ctrl is TextWatcher) return ctrl
        for (f in ctrl.javaClass.declaredFields) {
            if (Modifier.isStatic(f.modifiers)) continue
            if (TextWatcher::class.java.isAssignableFrom(f.type)) {
                val v = runCatching { f.apply { isAccessible = true }.get(ctrl) }.getOrNull()
                if (v != null) return v
            }
        }
        return null
    }

    private fun findLoadedStateInFlow(flowObj: Any, loadedClass: Class<*>): Any? {
        if (loadedClass.isInstance(flowObj)) return flowObj
        var cur: Class<*>? = flowObj.javaClass
        while (cur != null && cur != Any::class.java) {
            val candidates = cur.declaredMethods.filter { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.parameterCount == 0 &&
                    m.returnType == Any::class.java &&
                    m.name != "toString" &&
                    m.name != "clone"
            }.sortedBy { m ->
                when (m.name) {
                    "getValue", "b" -> 0
                    else -> 1
                }
            }
            for (m in candidates) {
                val v = runCatching { m.apply { isAccessible = true }.invoke(flowObj) }.getOrNull()
                if (v != null && loadedClass.isInstance(v)) return v
            }
            cur = cur.superclass
        }
        return null
    }

    private fun registerMentionCoordinator(coord: Any): Boolean {
        val isNew = latestMentionCoordinatorRef?.get() !== coord
        latestMentionCoordinatorRef = WeakReference(coord)
        synchronized(mentionCoordinatorRefs) {
            val it = mentionCoordinatorRefs.iterator()
            while (it.hasNext()) {
                val existing = it.next().get()
                if (existing == null || existing === coord) it.remove()
            }
            mentionCoordinatorRefs.add(WeakReference(coord))
        }
        return isNew
    }

    private fun resolveLiveMentionCoordinator(
        bridge: MentionNativeBridge,
        preferredEditText: EditText?,
    ): Pair<Any, Any>? {
        val candidates = ArrayList<Any>()
        synchronized(mentionCoordinatorRefs) {
            val it = mentionCoordinatorRefs.iterator()
            while (it.hasNext()) {
                val c = it.next().get()
                if (c == null) it.remove() else candidates.add(c)
            }
        }
        latestMentionCoordinatorRef?.get()?.let { latest ->
            if (candidates.none { it === latest }) candidates.add(latest)
        }
        var bestShown: Pair<Any, Any>? = null
        var bestAttached: Pair<Any, Any>? = null
        var bestFallback: Pair<Any, Any>? = null
        for (i in candidates.lastIndex downTo 0) {
            val coord = candidates[i]
            val ctrl = runCatching { bridge.controllerField.get(coord) }.getOrNull() ?: continue
            val ed = extractEditTextFromCoordinator(coord, bridge)
            if (preferredEditText != null && ed === preferredEditText) return coord to ctrl
            if (bestShown == null && ed != null && ed.isAttachedToWindow && ed.isShown) bestShown = coord to ctrl
            if (bestAttached == null && ed != null && ed.isAttachedToWindow) bestAttached = coord to ctrl
            if (bestFallback == null) bestFallback = coord to ctrl
        }
        return bestShown ?: bestAttached ?: bestFallback
    }

    private fun extractMentionItemsFromRawData(rawData: Any, bridge: MentionNativeBridge): List<Any> {
        val lists = bridge.rawMentionsListFields.mapNotNull { lf ->
            runCatching { lf.get(rawData) as? List<*> }.getOrNull()
        }
        val matchingList = lists.firstOrNull { list ->
            list.any { it != null && bridge.mentionDataClass.isInstance(it) }
        } ?: lists.firstOrNull() ?: return emptyList()
        return matchingList.filterNotNull().filter { bridge.mentionDataClass.isInstance(it) }
    }

    private fun updateCachedMentionItems(items: List<Any>, source: String) {
        if (items.isEmpty()) return
        val prevCount = cachedMentionItems.size
        cachedMentionItems = items.toList()
        cachedMentionItemsAtMs = System.currentTimeMillis()
        cachedMentionAccount = footerAccountName
        if (prevCount != items.size) {
            xlog(Log.INFO, "Cached ${items.size} native @ mentions via $source")
        }
    }

    private fun getValidCachedMentionItems(maxAgeMs: Long = 300_000L): List<Any> {
        val acct = footerAccountName
        if (acct.isNotEmpty() && cachedMentionAccount.isNotEmpty() && acct != cachedMentionAccount) {
            cachedMentionItems = emptyList()
            cachedMentionItemsAtMs = 0L
            return emptyList()
        }
        val items = cachedMentionItems
        if (items.isEmpty()) return emptyList()
        val age = System.currentTimeMillis() - cachedMentionItemsAtMs
        return if (age in 0L..maxAgeMs) items else emptyList()
    }

    private fun readStateFlowValue(flowObj: Any): Any? {
        var cur: Class<*>? = flowObj.javaClass
        while (cur != null && cur != Any::class.java) {
            val candidates = cur.declaredMethods.filter { m ->
                !Modifier.isStatic(m.modifiers) && m.parameterCount == 0 && m.returnType == Any::class.java &&
                    m.name != "toString" && m.name != "clone"
            }.sortedBy { if (it.name == "getValue" || it.name == "b") 0 else 1 }
            for (m in candidates) {
                val v = runCatching { m.apply { isAccessible = true }.invoke(flowObj) }
                if (v.isSuccess) return v.getOrNull()
            }
            cur = cur.superclass
        }
        return null
    }

    private fun setMutableStateFlowValue(flowObj: Any, newValue: Any?): Boolean {
        var cur: Class<*>? = flowObj.javaClass
        while (cur != null && cur != Any::class.java) {
            val setter = cur.declaredMethods.filter { m ->
                !Modifier.isStatic(m.modifiers) && m.parameterCount == 1 &&
                    m.parameterTypes[0] == Any::class.java && m.returnType == Void.TYPE
            }.sortedBy { if (it.name == "setValue" || it.name == "g") 0 else 1 }.firstOrNull()
            if (setter != null) {
                return runCatching {
                    setter.apply { isAccessible = true }.invoke(flowObj, newValue)
                    true
                }.getOrDefault(false)
            }
            cur = cur.superclass
        }
        return false
    }

    /** Wakes cafz.c (WhileSubscribed(5000,0)) via cafl's Boolean StateFlow without opening '@' popup. */
    private const val WARMUP_MENTION_SENTINEL = "gxu-mention-warmup"

    private fun hasMutableStateFlowSetter(flowObj: Any): Boolean {
        var cur: Class<out Any>? = flowObj.javaClass
        while (cur != null && cur != Any::class.java) {
            val hasSetter = cur.declaredMethods.any { m ->
                !Modifier.isStatic(m.modifiers) && m.parameterCount == 1 &&
                    m.parameterTypes[0] == Any::class.java && m.returnType == Void.TYPE
            }
            if (hasSetter) return true
            cur = cur.superclass
        }
        return false
    }

    private fun findViewModelMentionFlows(vm: Any, bridge: MentionNativeBridge): Pair<Any, Any>? {
        var triggerFlow: Any? = null
        var queryFlow: Any? = null
        for (f in vm.javaClass.declaredFields) {
            if (Modifier.isStatic(f.modifiers) || f.type.isPrimitive) continue
            val t = f.type
            if (t == String::class.java || t == List::class.java || t == Set::class.java) continue
            val fv = runCatching { f.apply { isAccessible = true }.get(vm) }.getOrNull() ?: continue
            if (!hasMutableStateFlowSetter(fv)) continue
            val curVal = readStateFlowValue(fv)
            when {
                queryFlow == null && curVal is String -> queryFlow = fv
                triggerFlow == null && (curVal == null || bridge.tagSymbolClass.isInstance(curVal)) -> triggerFlow = fv
            }
        }
        val trig = triggerFlow ?: return null
        val qry = queryFlow ?: return null
        return trig to qry
    }

    private fun activateViewModelMentionsFlow(vm: Any, bridge: MentionNativeBridge): Boolean {
        val (triggerFlow, queryFlow) = findViewModelMentionFlows(vm, bridge) ?: return false
        val curTrigger = readStateFlowValue(triggerFlow)
        val curQuery = readStateFlowValue(queryFlow) as? String ?: ""
        if (curTrigger != null && curQuery != WARMUP_MENTION_SENTINEL) return false
        if (!setMutableStateFlowValue(queryFlow, WARMUP_MENTION_SENTINEL)) return false
        if (curTrigger != null) setMutableStateFlowValue(triggerFlow, null)
        return setMutableStateFlowValue(triggerFlow, bridge.tagSymbolAt)
    }

    private fun resetViewModelMentionsFlow(vm: Any, bridge: MentionNativeBridge) {
        val (triggerFlow, queryFlow) = findViewModelMentionFlows(vm, bridge) ?: return
        val curQuery = readStateFlowValue(queryFlow) as? String
        if (curQuery == WARMUP_MENTION_SENTINEL) {
            setMutableStateFlowValue(triggerFlow, null)
            setMutableStateFlowValue(queryFlow, "")
        }
    }

    private fun activateControllerMentionsFlow(ctrl: Any?): Boolean {
        if (ctrl == null) return false
        var cur: Class<*>? = ctrl.javaClass
        while (cur != null && cur != Any::class.java) {
            for (f in cur.declaredFields) {
                if (Modifier.isStatic(f.modifiers) || f.type.isPrimitive) continue
                val t = f.type
                if (t == String::class.java || t == List::class.java || t == Set::class.java) continue
                val fv = runCatching { f.apply { isAccessible = true }.get(ctrl) }.getOrNull() ?: continue
                val v = readStateFlowValue(fv)
                if (v is Boolean) {
                    if (v) setMutableStateFlowValue(fv, java.lang.Boolean.FALSE)
                    if (setMutableStateFlowValue(fv, java.lang.Boolean.TRUE)) return true
                }
            }
            cur = cur.superclass
        }
        return false
    }

    private fun readLoadedMentionItems(coord: Any, ctrl: Any?, vm: Any, bridge: MentionNativeBridge): List<Any>? {
        val cacheObj = bridge.vmCacheField?.let { runCatching { it.get(vm) }.getOrNull() }
        for (holder in listOfNotNull(ctrl, vm, cacheObj)) {
            for (f in holder.javaClass.declaredFields) {
                if (Modifier.isStatic(f.modifiers) || f.type.isPrimitive) continue
                val t = f.type
                if (t == String::class.java || t == List::class.java || t == Set::class.java) continue
                if (holder !== cacheObj && t == bridge.mentionsCacheClass) continue
                val fv = runCatching { f.apply { isAccessible = true }.get(holder) }.getOrNull() ?: continue
                val stateVal = findLoadedStateInFlow(fv, bridge.mentionsLoadedClass) ?: continue
                val rawData = runCatching { bridge.loadedRawDataField.get(stateVal) }.getOrNull() ?: continue
                val items = extractMentionItemsFromRawData(rawData, bridge)
                if (items.isNotEmpty()) {
                    updateCachedMentionItems(items, source = "${holder.javaClass.simpleName}.${f.name}")
                }
                return items
            }
        }
        return null
    }

    private fun describeMentionFlowStates(ctrl: Any?, vm: Any, bridge: MentionNativeBridge): String {
        val parts = ArrayList<String>()
        val cacheObj = bridge.vmCacheField?.let { runCatching { it.get(vm) }.getOrNull() }
        for ((label, holder) in listOf("ctrl" to ctrl, "vm" to vm, "cache" to cacheObj)) {
            if (holder == null) { parts.add("$label=null"); continue }
            val descs = ArrayList<String>()
            for (f in holder.javaClass.declaredFields) {
                if (Modifier.isStatic(f.modifiers) || f.type.isPrimitive) continue
                val fv = runCatching { f.apply { isAccessible = true }.get(holder) }.getOrNull() ?: continue
                val flowVal = readStateFlowValue(fv) ?: continue
                val s = when (flowVal) {
                    is Collection<*> -> "${flowVal.javaClass.simpleName}(${flowVal.size})"
                    is Boolean -> flowVal.toString()
                    is String -> "str(${flowVal.length})"
                    else -> flowVal.javaClass.simpleName
                }
                descs.add("${f.name}=$s")
            }
            parts.add("$label(${holder.javaClass.simpleName})[${descs.joinToString(",")}]")
        }
        parts.add("cached=${cachedMentionItems.size}")
        return parts.joinToString(" | ")
    }

    private fun extractMentionAttachmentType(mentionObj: Any, bridge: MentionNativeBridge): Any? {
        var fallbackNone: Any? = null
        for (f in bridge.mentionDataObjFields) {
            val inner = runCatching { f.get(mentionObj) }.getOrNull() ?: continue
            if (bridge.attachmentTypeClass.isInstance(inner)) {
                if (!inner.javaClass.name.endsWith("\$None")) return inner
                fallbackNone = inner
                continue
            }
            var cur: Class<*>? = inner.javaClass
            while (cur != null && cur != Any::class.java) {
                for (sub in cur.declaredFields) {
                    if (Modifier.isStatic(sub.modifiers)) continue
                    if (!bridge.attachmentTypeClass.isAssignableFrom(sub.type)) continue
                    val v = runCatching { sub.apply { isAccessible = true }.get(inner) }.getOrNull() ?: continue
                    if (bridge.attachmentTypeClass.isInstance(v)) {
                        if (!v.javaClass.name.endsWith("\$None")) return v
                        if (fallbackNone == null) fallbackNone = v
                    }
                }
                cur = cur.superclass
            }
        }
        return fallbackNone
    }

    private fun extractMentionMatchNames(mentionObj: Any, bridge: MentionNativeBridge): List<String> {
        val out = ArrayList<String>(6)
        for (f in bridge.mentionDataStrFields) {
            val s = runCatching { f.get(mentionObj) as? String }.getOrNull()?.trim()
            if (!s.isNullOrEmpty()) out.add(s)
        }
        for (lf in bridge.mentionDataListFields) {
            val list = runCatching { lf.get(mentionObj) as? List<*> }.getOrNull() ?: continue
            for (item in list) { if (item is String && item.isNotBlank()) out.add(item.trim()) }
        }
        return out
    }

    private fun findMatchingMentionItem(
        available: List<Any>,
        targetToolName: String,
        bridge: MentionNativeBridge,
    ): Pair<Any, Any>? {
        val targetNorm = CompanionSettings.normalizeMentionName(targetToolName)
        if (targetNorm.isEmpty()) return null
        var partialHit: Pair<Any, Any>? = null
        for (item in available) {
            val attachType = extractMentionAttachmentType(item, bridge) ?: continue
            val names = extractMentionMatchNames(item, bridge)
            // Prefer displayName (index 1) & pattern (index 2), then aliases & id
            for (raw in names) {
                val norm = CompanionSettings.normalizeMentionName(raw)
                if (norm == targetNorm) {
                    return item to attachType
                }
                if (partialHit == null && (norm.startsWith("$targetNorm ") || norm.contains(targetNorm))) {
                    partialHit = item to attachType
                }
            }
        }
        return partialHit
    }

    fun warmUpMentionsIfNeeded(forceRefresh: Boolean = false): Boolean {
        val bridge = mentionBridge ?: return false
        val (coord, ctrl) = resolveLiveMentionCoordinator(bridge, latestMentionEditTextRef?.get()) ?: return false
        val vm = runCatching { bridge.getVmMethod.invoke(coord) }.getOrNull() ?: return false
        if (!forceRefresh) {
            val live = readLoadedMentionItems(coord, ctrl, vm, bridge)
            if (live != null && live.isNotEmpty()) return true
            if (getValidCachedMentionItems().isNotEmpty()) return true
        }
        val cacheObj = bridge.vmCacheField?.let { runCatching { it.get(vm) }.getOrNull() }
        val refreshed = if (cacheObj != null && bridge.cacheRefreshMethod != null) {
            runCatching { bridge.cacheRefreshMethod.invoke(cacheObj); true }.getOrDefault(false)
        } else false
        val subscribed = activateControllerMentionsFlow(ctrl)
        val vmActivated = activateViewModelMentionsFlow(vm, bridge)
        if (vmActivated) {
            var checks = 0
            fun pollWarmupCleanup() {
                val loaded = readLoadedMentionItems(coord, ctrl, vm, bridge)
                if ((loaded != null && loaded.isNotEmpty()) || getValidCachedMentionItems().isNotEmpty() || ++checks >= 25) {
                    resetViewModelMentionsFlow(vm, bridge)
                    return
                }
                mainHandler.postDelayed(::pollWarmupCleanup, 100L)
            }
            mainHandler.postDelayed(::pollWarmupCleanup, 120L)
        }
        if (refreshed || subscribed || vmActivated) {
            xlog(Log.INFO, "Triggered native mentions warm-up (cacheRefresh=$refreshed, ctrlFlow=$subscribed, vmFlow=$vmActivated)")
        }
        return refreshed || subscribed || vmActivated
    }

    fun getAttachedMentionNames(fallbackEditText: EditText? = null): Set<String> {
        val bridge = mentionBridge ?: return emptySet()
        val out = LinkedHashSet<String>()
        val coord = latestMentionCoordinatorRef?.get()
        val ctrl = coord?.let { runCatching { bridge.controllerField.get(it) }.getOrNull() }
        if (ctrl != null) {
            val mentions = runCatching { bridge.controllerGetMentionsMethod.invoke(ctrl) as? List<*> }.getOrNull()
            mentions?.filterNotNull()?.forEach { tm ->
                for (sf in bridge.taggedMentionStrFields) {
                    val s = runCatching { sf.get(tm) as? String }.getOrNull()
                    val norm = CompanionSettings.normalizeMentionName(s)
                    if (norm.isNotEmpty()) out.add(norm)
                }
            }
        }
        val ed = latestMentionEditTextRef?.get() ?: fallbackEditText
        val editable = ed?.text
        if (editable != null && editable.isNotEmpty()) {
            val spans = runCatching {
                editable.getSpans(0, editable.length, bridge.taggedMentionClass)
            }.getOrNull()
            spans?.filterNotNull()?.forEach { tm ->
                for (sf in bridge.taggedMentionStrFields) {
                    val s = runCatching { sf.get(tm) as? String }.getOrNull()
                    val norm = CompanionSettings.normalizeMentionName(s)
                    if (norm.isNotEmpty()) out.add(norm)
                }
            }
        }
        return out
    }

    fun insertQuickMentions(
        toolNames: List<String>,
        fallbackEditText: EditText? = null,
        onComplete: (NativeMentionInsertResult) -> Unit,
    ) {
        val requested = toolNames.map { it.trim().trimStart('@').trim() }.filter { it.isNotEmpty() }
        if (requested.isEmpty()) {
            onComplete(NativeMentionInsertResult(emptyList(), emptyList(), emptyList(), 0))
            return
        }
        val bridge = mentionBridge
        if (bridge == null) {
            onComplete(NativeMentionInsertResult(emptyList(), emptyList(), requested, 0, error = "hook_inactive"))
            return
        }
        val resolved = resolveLiveMentionCoordinator(bridge, fallbackEditText)
        if (resolved == null) {
            val hasCoord = latestMentionCoordinatorRef?.get() != null ||
                synchronized(mentionCoordinatorRefs) { mentionCoordinatorRefs.any { it.get() != null } }
            onComplete(
                NativeMentionInsertResult(
                    emptyList(), emptyList(), requested, 0,
                    error = if (hasCoord) "controller_detached" else "coordinator_not_bound",
                ),
            )
            return
        }
        val (coord, ctrl) = resolved
        val vm = runCatching { bridge.getVmMethod.invoke(coord) }.getOrNull()
        if (vm == null) {
            onComplete(NativeMentionInsertResult(emptyList(), emptyList(), requested, 0, error = "vm_unavailable"))
            return
        }
        val editText = extractEditTextFromCoordinator(coord, bridge) ?: latestMentionEditTextRef?.get() ?: fallbackEditText
        if (editText == null) {
            onComplete(NativeMentionInsertResult(emptyList(), emptyList(), requested, 0, error = "edit_text_missing"))
            return
        }
        latestMentionEditTextRef = WeakReference(editText)

        val watcher = findMentionWatcher(ctrl)
        if (watcher == null) {
            onComplete(NativeMentionInsertResult(emptyList(), emptyList(), requested, 0, error = "watcher_missing"))
            return
        }
        val triggerPosField = watcher.javaClass.declaredFields.firstOrNull {
            !Modifier.isStatic(it.modifiers) && it.type == Int::class.javaPrimitiveType
        }?.apply { isAccessible = true }
        val tagSymbolField = watcher.javaClass.declaredFields.firstOrNull {
            !Modifier.isStatic(it.modifiers) && it.type == bridge.tagSymbolClass
        }?.apply { isAccessible = true }
        if (triggerPosField == null || tagSymbolField == null) {
            onComplete(NativeMentionInsertResult(emptyList(), emptyList(), requested, 0, error = "watcher_fields_missing"))
            return
        }

        fun executeWithAvailable(available: List<Any>) {
            val attached = getAttachedMentionNames(editText).toMutableSet()
            val inserted = ArrayList<String>()
            val skipped = ArrayList<String>()
            val missing = ArrayList<String>()

            for (toolName in requested) {
                val norm = CompanionSettings.normalizeMentionName(toolName)
                if (norm in attached) {
                    skipped.add(toolName)
                    continue
                }
                val hit = findMatchingMentionItem(available, toolName, bridge)
                if (hit == null) {
                    missing.add(toolName)
                    continue
                }
                val (mentionItem, attachmentType) = hit
                val editable = editText.text
                if (editable == null) {
                    missing.add(toolName)
                    continue
                }
                val appendedSpace = editable.isNotEmpty() && !editable[editable.length - 1].isWhitespace()
                if (appendedSpace) editable.append(' ')
                val safeSlot = editable.length
                val spansBefore = runCatching {
                    editable.getSpans(0, editable.length, bridge.taggedMentionClass).size
                }.getOrDefault(0)
                val ok = runCatching {
                    editText.setSelection(safeSlot)
                    if (editText.selectionStart != safeSlot || editText.selectionEnd != safeSlot) {
                        Selection.setSelection(editable, safeSlot)
                    }
                    triggerPosField.setInt(watcher, safeSlot)
                    tagSymbolField.set(watcher, bridge.tagSymbolAt)
                    if (bridge.selectMethod.parameterCount == 3) {
                        bridge.selectMethod.invoke(coord, mentionItem, attachmentType, 1)
                    } else {
                        bridge.selectMethod.invoke(coord, mentionItem, attachmentType)
                    }
                    val spansAfter = editable.getSpans(0, editable.length, bridge.taggedMentionClass).size
                    spansAfter > spansBefore || norm in getAttachedMentionNames(editText)
                }.onFailure { t ->
                    xlog(Log.WARN, "Native mention select failed for '$toolName': ${t.message}", t)
                }.getOrDefault(false)
                if (ok) {
                    inserted.add(toolName)
                    attached.add(norm)
                } else {
                    if (appendedSpace && editable.isNotEmpty() && editable[editable.length - 1] == ' ') {
                        editable.delete(editable.length - 1, editable.length)
                    }
                    xlog(Log.WARN, "Native mention select did not attach '$toolName' (slot=$safeSlot sel=${editText.selectionStart}..${editText.selectionEnd})")
                    missing.add(toolName)
                }
            }

            // Move caret cleanly to the end of the prompt and keep blinking cursor visible
            runCatching {
                val len = editText.text?.length ?: 0
                editText.isCursorVisible = true
                editText.setSelection(len)
                if (!editText.hasFocus() && editText.isShown) editText.requestFocus()
            }
            editText.post {
                runCatching {
                    if (editText.isAttachedToWindow && editText.isShown) {
                        editText.isCursorVisible = true
                        val curLen = editText.text?.length ?: 0
                        val pos = editText.selectionEnd.coerceIn(0, curLen)
                        editText.setSelection(pos)
                    }
                }
            }
            xlog(
                Log.INFO,
                "Native QuickMention complete: inserted=$inserted skipped=$skipped missing=$missing available=${available.size}",
            )
            onComplete(NativeMentionInsertResult(inserted, skipped, missing, available.size))
        }

        val immediate = readLoadedMentionItems(coord, ctrl, vm, bridge)
        if (immediate != null && immediate.isNotEmpty()) {
            executeWithAvailable(immediate)
            return
        }

        val cached = getValidCachedMentionItems()
        if (cached.isNotEmpty()) {
            val curAttached = getAttachedMentionNames(editText)
            val allInCache = requested.all { req ->
                val norm = CompanionSettings.normalizeMentionName(req)
                norm in curAttached || findMatchingMentionItem(cached, req, bridge) != null
            }
            if (allInCache) {
                executeWithAvailable(cached)
                return
            }
        }

        val cacheObj = bridge.vmCacheField?.let { runCatching { it.get(vm) }.getOrNull() }
        val refreshed = if (cacheObj != null && bridge.cacheRefreshMethod != null) {
            runCatching { bridge.cacheRefreshMethod.invoke(cacheObj); true }.getOrDefault(false)
        } else false
        val subscribed = activateControllerMentionsFlow(ctrl)
        val vmActivated = activateViewModelMentionsFlow(vm, bridge)
        xlog(Log.INFO, "QuickMention cold wake-up: cacheRefreshed=$refreshed ctrlFlow=$subscribed vmFlow=$vmActivated cached=${cached.size}")

        var attempts = 0
        val maxAttempts = 35
        fun pollLoaded() {
            val loaded = readLoadedMentionItems(coord, ctrl, vm, bridge)
            if (loaded != null && loaded.isNotEmpty()) {
                if (vmActivated) resetViewModelMentionsFlow(vm, bridge)
                executeWithAvailable(loaded)
                return
            }
            val freshCached = getValidCachedMentionItems()
            if (freshCached.isNotEmpty() && freshCached !== cached) {
                if (vmActivated) resetViewModelMentionsFlow(vm, bridge)
                executeWithAvailable(freshCached)
                return
            }
            attempts++
            if (attempts == 12) {
                if (subscribed) activateControllerMentionsFlow(ctrl)
                if (vmActivated) activateViewModelMentionsFlow(vm, bridge)
            }
            if (attempts >= maxAttempts) {
                if (vmActivated) resetViewModelMentionsFlow(vm, bridge)
                val finalItems = loaded?.takeIf { it.isNotEmpty() } ?: getValidCachedMentionItems()
                if (finalItems.isEmpty()) {
                    xlog(Log.WARN, "QuickMention load timed out (${attempts}x90ms): ${describeMentionFlowStates(ctrl, vm, bridge)}")
                }
                executeWithAvailable(finalItems)
                return
            }
            mainHandler.postDelayed(::pollLoaded, 90L)
        }
        mainHandler.postDelayed(::pollLoaded, 70L)
    }

    private fun computeLeadingMentionSlot(editable: android.text.Editable, taggedMentionClass: Class<*>): Int {
        if (editable.isEmpty()) return 0
        val spans = runCatching { editable.getSpans(0, editable.length, taggedMentionClass) }.getOrNull()
            .orEmpty()
            .mapNotNull { sp ->
                val s = editable.getSpanStart(sp)
                val e = editable.getSpanEnd(sp)
                if (s >= 0 && e > s) s to e else null
            }
            .sortedBy { it.first }
        var cursor = 0
        for ((s, e) in spans) {
            var ws = cursor
            while (ws < s && editable[ws].isWhitespace()) ws++
            if (ws == s) {
                cursor = e
            } else {
                break
            }
        }
        if (cursor <= 0) return 0
        return if (cursor < editable.length && editable[cursor].isWhitespace()) {
            cursor + 1
        } else {
            editable.insert(cursor, " ")
            cursor + 1
        }
    }
}
