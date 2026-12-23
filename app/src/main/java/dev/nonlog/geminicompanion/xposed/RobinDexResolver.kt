package dev.nonlog.geminicompanion.xposed

import android.content.Context
import android.os.Build
import android.util.Log
import org.json.JSONObject
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.enums.StringMatchType
import java.io.File
import java.io.RandomAccessFile
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

/**
 * Version-independent DexKit runtime symbol resolver + per-version disk cache (`noBackupFilesDir`).
 *
 * - On normal launches (same Google App `versionCode` + `lastUpdateTime` + APK size/mtime + schema),
 *   reads the cached symbol map in < 1 ms without loading `libdexkit.so` into memory.
 * - Whenever Google Play Store updates the Google App, automatically scans `base.apk` via DexKit C++
 *   using stable Kotlin `data class` `toString()` prefixes, enum names, resource identifiers, and
 *   method type signatures (~120–250 ms once per app update) and atomically caches the result.
 */
data class RobinHookMap(
    val schemaVersion: Int = SCHEMA_VERSION,
    val fingerprint: String,
    val hostVersionName: String,
    val hostVersionCode: Long,
    // 1. SideNav Compose
    val sideNavComposeClass: String,
    val screenArgsClass: String,
    val uiStateClass: String,
    val sectionHeaderClass: String,
    val quickLinkClass: String,
    val quickLinkEnumClass: String,
    val folderItemClass: String,
    val threadItemClass: String,
    val spacerItemClass: String,
    val settingsItemClass: String,
    val quickLinkClickClass: String,
    val sideNavHandlerClass: String,
    val newChatClickMethod: String = "",
    val longClickLambdaClass: String,
    val kotlinUnitClass: String,
    val mutableStateClass: String,
    val structuralPolicyClass: String,
    // 2. Compose Vector Icons (63 custom 960x960 icons)
    val painterIconClass: String,
    val resourceIconClass: String,
    val bitmapPainterClass: String,
    val androidImageBitmapClass: String,
    val iconRendererClass: String,
    val iconRendererMethod: String,
    val folderRowLambdaClass: String,
    // 3. Compose Thread Menu & Legacy Thread Bottom Sheet
    val composeThreadMenuClass: String,
    val composeThreadMenuMethod: String,
    val threadActionItemClass: String,
    val threadActionEnumClass: String,
    val composeMenuActionHandlerClass: String,
    val threadSheetFragClass: String,
    val threadSheetCollectorClass: String,
    // 4. AutoHigh (ModeSelectorViewModel)
    val autoHighCoroutineClass: String,
    val modeSelectorDataClass: String,
    val thinkingUiModelClass: String,
    val thinkingOptionClass: String,
    val thinkingSelectCoroutineClass: String,
    val coroutinesLaunchClass: String,
    val coroutinesLaunchMethod: String,
    // 5. Quota & Hilt Background Refresh (UsageLimitsViewModel)
    val usageLimitsDataClass: String,
    val gxuUsageClass: String,
    val quotaSuccessClass: String,
    val hiltVmMapClass: String,
    val hiltVmMapMethod: String,
    // 6. Native @ Mentions (InputMentionsViewModel + Coordinator)
    val mentionCoordinatorClass: String = "",
    val mentionCoordinatorAttachMethod: String = "",
    val mentionCoordinatorSelectMethod: String = "",
    val mentionCoordinatorGetVmMethod: String = "",
    val mentionDataClass: String = "",
    val rawMentionsDataClass: String = "",
    val mentionsLoadedClass: String = "",
    val mentionsCacheClass: String = "",
    // 7. Compose ListItemColors & Pill Tint Hook
    val listItemColorsClass: String = "",
    val listItemComposableClass: String = "",
    val listItemComposableMethod: String = "",
    val modifierPaddingClass: String = "",
    val modifierPaddingMethod: String = "",
) {
    fun toJsonString(): String = JSONObject().apply {
        put("schemaVersion", schemaVersion)
        put("fingerprint", fingerprint)
        put("hostVersionName", hostVersionName)
        put("hostVersionCode", hostVersionCode)

        put("sideNavComposeClass", sideNavComposeClass)
        put("screenArgsClass", screenArgsClass)
        put("uiStateClass", uiStateClass)
        put("sectionHeaderClass", sectionHeaderClass)
        put("quickLinkClass", quickLinkClass)
        put("quickLinkEnumClass", quickLinkEnumClass)
        put("folderItemClass", folderItemClass)
        put("threadItemClass", threadItemClass)
        put("spacerItemClass", spacerItemClass)
        put("settingsItemClass", settingsItemClass)
        put("quickLinkClickClass", quickLinkClickClass)
        put("sideNavHandlerClass", sideNavHandlerClass)
        put("newChatClickMethod", newChatClickMethod)
        put("longClickLambdaClass", longClickLambdaClass)
        put("kotlinUnitClass", kotlinUnitClass)
        put("mutableStateClass", mutableStateClass)
        put("structuralPolicyClass", structuralPolicyClass)

        put("painterIconClass", painterIconClass)
        put("resourceIconClass", resourceIconClass)
        put("bitmapPainterClass", bitmapPainterClass)
        put("androidImageBitmapClass", androidImageBitmapClass)
        put("iconRendererClass", iconRendererClass)
        put("iconRendererMethod", iconRendererMethod)
        put("folderRowLambdaClass", folderRowLambdaClass)

        put("composeThreadMenuClass", composeThreadMenuClass)
        put("composeThreadMenuMethod", composeThreadMenuMethod)
        put("threadActionItemClass", threadActionItemClass)
        put("threadActionEnumClass", threadActionEnumClass)
        put("composeMenuActionHandlerClass", composeMenuActionHandlerClass)
        put("threadSheetFragClass", threadSheetFragClass)
        put("threadSheetCollectorClass", threadSheetCollectorClass)

        put("autoHighCoroutineClass", autoHighCoroutineClass)
        put("modeSelectorDataClass", modeSelectorDataClass)
        put("thinkingUiModelClass", thinkingUiModelClass)
        put("thinkingOptionClass", thinkingOptionClass)
        put("thinkingSelectCoroutineClass", thinkingSelectCoroutineClass)
        put("coroutinesLaunchClass", coroutinesLaunchClass)
        put("coroutinesLaunchMethod", coroutinesLaunchMethod)

        put("usageLimitsDataClass", usageLimitsDataClass)
        put("gxuUsageClass", gxuUsageClass)
        put("quotaSuccessClass", quotaSuccessClass)
        put("hiltVmMapClass", hiltVmMapClass)
        put("hiltVmMapMethod", hiltVmMapMethod)

        put("mentionCoordinatorClass", mentionCoordinatorClass)
        put("mentionCoordinatorAttachMethod", mentionCoordinatorAttachMethod)
        put("mentionCoordinatorSelectMethod", mentionCoordinatorSelectMethod)
        put("mentionCoordinatorGetVmMethod", mentionCoordinatorGetVmMethod)
        put("mentionDataClass", mentionDataClass)
        put("rawMentionsDataClass", rawMentionsDataClass)
        put("mentionsLoadedClass", mentionsLoadedClass)
        put("mentionsCacheClass", mentionsCacheClass)

        put("listItemColorsClass", listItemColorsClass)
        put("listItemComposableClass", listItemComposableClass)
        put("listItemComposableMethod", listItemComposableMethod)
        put("modifierPaddingClass", modifierPaddingClass)
        put("modifierPaddingMethod", modifierPaddingMethod)
    }.toString()

    companion object {
        const val SCHEMA_VERSION = 11

        fun fromJsonString(raw: String): RobinHookMap? = runCatching {
            val o = JSONObject(raw)
            if (o.optInt("schemaVersion", 0) != SCHEMA_VERSION) return null
            RobinHookMap(
                schemaVersion = SCHEMA_VERSION,
                fingerprint = o.getString("fingerprint"),
                hostVersionName = o.optString("hostVersionName", ""),
                hostVersionCode = o.optLong("hostVersionCode", 0L),
                sideNavComposeClass = o.optString("sideNavComposeClass", ""),
                screenArgsClass = o.optString("screenArgsClass", ""),
                uiStateClass = o.optString("uiStateClass", ""),
                sectionHeaderClass = o.optString("sectionHeaderClass", ""),
                quickLinkClass = o.optString("quickLinkClass", ""),
                quickLinkEnumClass = o.optString("quickLinkEnumClass", ""),
                folderItemClass = o.optString("folderItemClass", ""),
                threadItemClass = o.optString("threadItemClass", ""),
                spacerItemClass = o.optString("spacerItemClass", ""),
                settingsItemClass = o.optString("settingsItemClass", ""),
                quickLinkClickClass = o.optString("quickLinkClickClass", ""),
                sideNavHandlerClass = o.optString("sideNavHandlerClass", ""),
                newChatClickMethod = o.optString("newChatClickMethod", ""),
                longClickLambdaClass = o.optString("longClickLambdaClass", ""),
                kotlinUnitClass = o.optString("kotlinUnitClass", ""),
                mutableStateClass = o.optString("mutableStateClass", ""),
                structuralPolicyClass = o.optString("structuralPolicyClass", ""),
                painterIconClass = o.optString("painterIconClass", ""),
                resourceIconClass = o.optString("resourceIconClass", ""),
                bitmapPainterClass = o.optString("bitmapPainterClass", ""),
                androidImageBitmapClass = o.optString("androidImageBitmapClass", ""),
                iconRendererClass = o.optString("iconRendererClass", ""),
                iconRendererMethod = o.optString("iconRendererMethod", ""),
                folderRowLambdaClass = o.optString("folderRowLambdaClass", ""),
                composeThreadMenuClass = o.optString("composeThreadMenuClass", ""),
                composeThreadMenuMethod = o.optString("composeThreadMenuMethod", ""),
                threadActionItemClass = o.optString("threadActionItemClass", ""),
                threadActionEnumClass = o.optString("threadActionEnumClass", ""),
                composeMenuActionHandlerClass = o.optString("composeMenuActionHandlerClass", ""),
                threadSheetFragClass = o.optString("threadSheetFragClass", ""),
                threadSheetCollectorClass = o.optString("threadSheetCollectorClass", ""),
                autoHighCoroutineClass = o.optString("autoHighCoroutineClass", ""),
                modeSelectorDataClass = o.optString("modeSelectorDataClass", ""),
                thinkingUiModelClass = o.optString("thinkingUiModelClass", ""),
                thinkingOptionClass = o.optString("thinkingOptionClass", ""),
                thinkingSelectCoroutineClass = o.optString("thinkingSelectCoroutineClass", ""),
                coroutinesLaunchClass = o.optString("coroutinesLaunchClass", ""),
                coroutinesLaunchMethod = o.optString("coroutinesLaunchMethod", ""),
                usageLimitsDataClass = o.optString("usageLimitsDataClass", ""),
                gxuUsageClass = o.optString("gxuUsageClass", ""),
                quotaSuccessClass = o.optString("quotaSuccessClass", ""),
                hiltVmMapClass = o.optString("hiltVmMapClass", ""),
                hiltVmMapMethod = o.optString("hiltVmMapMethod", ""),
                mentionCoordinatorClass = o.optString("mentionCoordinatorClass", ""),
                mentionCoordinatorAttachMethod = o.optString("mentionCoordinatorAttachMethod", ""),
                mentionCoordinatorSelectMethod = o.optString("mentionCoordinatorSelectMethod", ""),
                mentionCoordinatorGetVmMethod = o.optString("mentionCoordinatorGetVmMethod", ""),
                mentionDataClass = o.optString("mentionDataClass", ""),
                rawMentionsDataClass = o.optString("rawMentionsDataClass", ""),
                mentionsLoadedClass = o.optString("mentionsLoadedClass", ""),
                mentionsCacheClass = o.optString("mentionsCacheClass", ""),
                listItemColorsClass = o.optString("listItemColorsClass", ""),
                listItemComposableClass = o.optString("listItemComposableClass", ""),
                listItemComposableMethod = o.optString("listItemComposableMethod", ""),
                modifierPaddingClass = o.optString("modifierPaddingClass", ""),
                modifierPaddingMethod = o.optString("modifierPaddingMethod", ""),
            )
        }.getOrNull()
    }
}

object RobinDexResolver {
    private const val CACHE_FILE_NAME = "gemini_companion_dexkit_map_v1.json"
    private const val LOCK_FILE_NAME = "gemini_companion_dexkit_map_v1.lock"
    private const val MODE_SELECTOR_VM_CLASS =
        "com.google.android.apps.search.assistant.surfaces.voice.robin.ui.chat.ModeSelectorViewModel"
    private const val USAGE_LIMITS_VM_CLASS =
        "com.google.android.apps.search.assistant.surfaces.voice.robin.ui.usagelimits.UsageLimitsViewModel"
    private const val INPUT_MENTIONS_VM_CLASS =
        "com.google.android.apps.search.assistant.surfaces.voice.robin.ui.mentions.InputMentionsViewModel"
    private const val MENTION_ATTACHMENT_TYPE_CLASS =
        "com.google.android.apps.search.assistant.surfaces.voice.robin.ui.mentions.MentionAttachmentType"
    private const val MENTION_SURFACE_CLASS =
        "com.google.android.apps.search.assistant.surfaces.voice.robin.ui.mentions.MentionSurface"

    private val nativeLoaded = AtomicBoolean(false)
    private val resolveLock = Any()

    @Volatile
    private var memoryCached: RobinHookMap? = null

    fun extractOnLoadMoreToken(argsToString: String): String? {
        val marker = ", onLoadMore="
        val start = argsToString.indexOf(marker)
        if (start < 0) return null
        val valStart = start + marker.length
        val end = argsToString.indexOf(", onToggleSection=", valStart)
        if (end <= valStart) return null
        return argsToString.substring(valStart, end).trim().takeIf { it.isNotEmpty() }
    }

    fun detectVanishedThreadIds(
        prevOrderedIds: List<String>,
        curIds: Set<String>,
        hasLoaderTail: Boolean,
        maxVanished: Int = 3,
    ): Set<String> {
        if (prevOrderedIds.isEmpty() || curIds.isEmpty()) return emptySet()
        // Guard against pagination resets (e.g. 60 -> 20 when drawer reopens or refreshes).
        if (curIds.size < prevOrderedIds.size - maxVanished) return emptySet()
        val prevSet = prevOrderedIds.toSet()
        val vanished = prevSet - curIds
        if (vanished.isEmpty() || vanished.size > maxVanished) return emptySet()
        if (!hasLoaderTail) return vanished
        if (curIds.size < prevOrderedIds.size) return vanished
        val addedCount = (curIds - prevSet).size
        if (addedCount == 0) return vanished
        val tailSlice = prevOrderedIds.takeLast(addedCount.coerceAtMost(prevOrderedIds.size)).toSet()
        return vanished - tailSlice
    }

    /**
     * Parses Google TikTok's `AccountData.pb` protobuf wire bytes into a map of
     * `accountId (string) -> lowercase email` without any Android or protobuf runtime dependency.
     *
     * Wire schema (verified on Google App):
     * - Top-level repeated field 2 (map entry):
     *   - field 1 (varint): accountId
     *   - field 2 (length-delimited): AccountRecord
     *     - field 1 (varint): accountId
     *     - field 2 (length-delimited): AccountInfo
     *       - field 3 (string): email (contains '@')
     */
    data class TikTokAccountDirectory(
        val emailById: Map<String, String> = emptyMap(),
        val emailByName: Map<String, String> = emptyMap(),
    )

    fun parseTikTokAccountEmails(bytes: ByteArray): Map<String, String> =
        parseTikTokAccountDirectory(bytes).emailById

    fun parseTikTokAccountDirectory(bytes: ByteArray): TikTokAccountDirectory {
        val emailById = LinkedHashMap<String, String>()
        val emailByName = LinkedHashMap<String, String>()
        val ambiguousNames = HashSet<String>()

        fun readVarint(buf: ByteArray, start: Int, limit: Int): Pair<Long, Int>? {
            var pos = start
            var shift = 0
            var result = 0L
            while (pos < limit && shift < 64) {
                val b = buf[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result to pos
                shift += 7
            }
            return null
        }

        fun skipField(buf: ByteArray, wireType: Int, pos: Int, limit: Int): Int? = when (wireType) {
            0 -> readVarint(buf, pos, limit)?.second
            1 -> if (pos + 8 <= limit) pos + 8 else null
            2 -> {
                val (len, next) = readVarint(buf, pos, limit) ?: return null
                val end = next + len.toInt()
                if (len < 0 || end > limit) null else end
            }
            5 -> if (pos + 4 <= limit) pos + 4 else null
            else -> null
        }

        fun extractAccountInfo(buf: ByteArray, start: Int, limit: Int): Pair<String?, List<String>> {
            var pos = start
            var email: String? = null
            val names = ArrayList<String>()
            while (pos < limit) {
                val (tag, afterTag) = readVarint(buf, pos, limit) ?: break
                val fieldNum = (tag ushr 3).toInt()
                val wireType = (tag and 0x07).toInt()
                if (wireType == 2) {
                    val (len, strStart) = readVarint(buf, afterTag, limit) ?: break
                    val strEnd = strStart + len.toInt()
                    if (len >= 0 && strEnd <= limit) {
                        val raw = String(buf, strStart, len.toInt(), Charsets.UTF_8).trim()
                        if (raw.isNotEmpty() && !raw.any { it.code < 0x20 }) {
                            val lower = raw.lowercase(java.util.Locale.US)
                            if (lower.contains('@') && !lower.contains(' ')) {
                                if (fieldNum == 3 || email == null) email = lower
                            } else if (
                                !lower.startsWith("http://") &&
                                !lower.startsWith("https://") &&
                                lower != "google" &&
                                lower != "pseudonymous" &&
                                lower != "incognito" &&
                                !lower.startsWith("(") &&
                                !lower.all { it.isDigit() }
                            ) {
                                names.add(lower)
                            }
                        }
                    }
                    pos = strEnd
                } else {
                    pos = skipField(buf, wireType, afterTag, limit) ?: break
                }
            }
            return email to names
        }

        fun parseAccountRecord(buf: ByteArray, start: Int, limit: Int): Triple<Long, String, List<String>>? {
            var pos = start
            var acctId: Long? = null
            var email: String? = null
            var names: List<String> = emptyList()
            while (pos < limit) {
                val (tag, afterTag) = readVarint(buf, pos, limit) ?: break
                val fieldNum = (tag ushr 3).toInt()
                val wireType = (tag and 0x07).toInt()
                when {
                    fieldNum == 1 && wireType == 0 -> {
                        val (v, next) = readVarint(buf, afterTag, limit) ?: break
                        acctId = v
                        pos = next
                    }
                    fieldNum == 2 && wireType == 2 -> {
                        val (len, msgStart) = readVarint(buf, afterTag, limit) ?: break
                        val msgEnd = msgStart + len.toInt()
                        if (len >= 0 && msgEnd <= limit) {
                            val (em, ns) = extractAccountInfo(buf, msgStart, msgEnd)
                            email = em
                            names = ns
                        }
                        pos = msgEnd
                    }
                    else -> pos = skipField(buf, wireType, afterTag, limit) ?: break
                }
            }
            val id = acctId ?: return null
            val em = email ?: return null
            return Triple(id, em, names)
        }

        var pos = 0
        val limit = bytes.size
        while (pos < limit) {
            val (tag, afterTag) = readVarint(bytes, pos, limit) ?: break
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x07).toInt()
            if (fieldNum == 2 && wireType == 2) {
                val (entryLen, entryStart) = readVarint(bytes, afterTag, limit) ?: break
                val entryEnd = entryStart + entryLen.toInt()
                if (entryLen >= 0 && entryEnd <= limit) {
                    var ePos = entryStart
                    var mapKey: Long? = null
                    while (ePos < entryEnd) {
                        val (eTag, eAfterTag) = readVarint(bytes, ePos, entryEnd) ?: break
                        val eField = (eTag ushr 3).toInt()
                        val eWire = (eTag and 0x07).toInt()
                        when {
                            eField == 1 && eWire == 0 -> {
                                val (k, next) = readVarint(bytes, eAfterTag, entryEnd) ?: break
                                mapKey = k
                                ePos = next
                            }
                            eField == 2 && eWire == 2 -> {
                                val (recLen, recStart) = readVarint(bytes, eAfterTag, entryEnd) ?: break
                                val recEnd = recStart + recLen.toInt()
                                if (recLen >= 0 && recEnd <= entryEnd) {
                                    val parsed = parseAccountRecord(bytes, recStart, recEnd)
                                    if (parsed != null) {
                                        val keyStr = (mapKey ?: parsed.first).toString()
                                        emailById[keyStr] = parsed.second
                                        emailByName[parsed.second] = parsed.second
                                        for (n in parsed.third) {
                                            val existing = emailByName[n]
                                            if (existing == null && !ambiguousNames.contains(n)) {
                                                emailByName[n] = parsed.second
                                            } else if (existing != null && existing != parsed.second) {
                                                emailByName.remove(n)
                                                ambiguousNames.add(n)
                                            }
                                        }
                                    }
                                }
                                ePos = recEnd
                            }
                            else -> ePos = skipField(bytes, eWire, eAfterTag, entryEnd) ?: break
                        }
                    }
                }
                pos = entryEnd
            } else {
                pos = skipField(bytes, wireType, afterTag, limit) ?: break
            }
        }
        return TikTokAccountDirectory(emailById = emailById, emailByName = emailByName)
    }

    fun isRobinEligibleProcess(processName: String): Boolean {
        if (processName.isBlank()) return true
        return processName == "com.google.android.googlequicksearchbox" ||
            processName.endsWith(":search")
    }

    fun resolveOrScan(
        context: Context,
        classLoader: ClassLoader,
        logger: (Int, String, Throwable?) -> Unit,
    ): RobinHookMap? {
        memoryCached?.let { return it }

        synchronized(resolveLock) {
            memoryCached?.let { return it }

            val apkPath = context.applicationInfo?.sourceDir.orEmpty()
            if (apkPath.isEmpty()) {
                logger(Log.WARN, "DexKit resolver skipped: empty host sourceDir", null)
                return null
            }

            val pkgInfo = runCatching {
                context.packageManager.getPackageInfo(context.packageName, 0)
            }.getOrNull()
            val vCode = pkgInfo?.longVersionCode ?: 0L
            val vName = pkgInfo?.versionName.orEmpty()
            val lastUpdate = pkgInfo?.lastUpdateTime ?: 0L
            val apkFile = File(apkPath)
            val fingerprint = "${vCode}:${lastUpdate}:${apkFile.length()}:${apkFile.lastModified()}:s${RobinHookMap.SCHEMA_VERSION}"

            val baseDir = context.noBackupFilesDir ?: context.filesDir
            val cacheFile = File(baseDir, CACHE_FILE_NAME)

            readValidCache(cacheFile, fingerprint, classLoader)?.let { hit ->
                memoryCached = hit
                logger(
                    Log.INFO,
                    "Loaded cached DexKit hook map for Google App $vName ($vCode) in <1ms [sideNav=${hit.sideNavComposeClass}]",
                    null,
                )
                return hit
            }

            // Cross-process file lock so main & :search never double-scan simultaneously after an update
            val lockFile = File(baseDir, LOCK_FILE_NAME)
            return runCatching {
                RandomAccessFile(lockFile, "rw").use { raf ->
                    raf.channel.lock().use {
                        readValidCache(cacheFile, fingerprint, classLoader)?.let { secondHit ->
                            memoryCached = secondHit
                            logger(
                                Log.INFO,
                                "Loaded newly written DexKit hook map for Google App $vName ($vCode)",
                                null,
                            )
                            return@use secondHit
                        }

                        val t0 = System.currentTimeMillis()
                        ensureNativeDexKitLoaded(context, logger)
                        val scanned = scanHostApk(apkPath, vName, vCode, fingerprint, classLoader, logger)
                        val elapsed = System.currentTimeMillis() - t0
                        writeCacheAtomically(cacheFile, scanned.toJsonString())
                        memoryCached = scanned
                        logger(
                            Log.INFO,
                            "DexKit auto-resolved Google App $vName ($vCode) in ${elapsed}ms -> cached [sideNav=${scanned.sideNavComposeClass}, menu=${scanned.composeThreadMenuClass}.${scanned.composeThreadMenuMethod}, icon=${scanned.iconRendererClass}.${scanned.iconRendererMethod}]",
                            null,
                        )
                        scanned
                    }
                }
            }.onFailure { t ->
                logger(Log.ERROR, "DexKit auto-resolve failed for $vName ($vCode): ${t.message}", t)
            }.getOrNull()
        }
    }

    private fun readValidCache(cacheFile: File, expectedFingerprint: String, cl: ClassLoader): RobinHookMap? {
        if (!cacheFile.isFile || cacheFile.length() <= 16L) return null
        val parsed = runCatching { RobinHookMap.fromJsonString(cacheFile.readText()) }.getOrNull() ?: return null
        if (parsed.fingerprint != expectedFingerprint) return null
        val valid = runCatching {
            Class.forName(parsed.sideNavComposeClass, false, cl)
            true
        }.getOrDefault(false)
        return if (valid) parsed else null
    }

    private fun writeCacheAtomically(cacheFile: File, json: String) {
        runCatching {
            cacheFile.parentFile?.mkdirs()
            val tmp = File(cacheFile.parentFile, "${cacheFile.name}.tmp.${ android.os.Process.myPid() }")
            tmp.writeText(json)
            if (!tmp.renameTo(cacheFile)) {
                cacheFile.writeText(json)
                tmp.delete()
            }
        }
    }

    private fun ensureNativeDexKitLoaded(hostContext: Context, logger: (Int, String, Throwable?) -> Unit) {
        if (nativeLoaded.get()) return
        val directOk = runCatching {
            System.loadLibrary("dexkit")
            true
        }.getOrDefault(false)
        if (directOk) {
            nativeLoaded.set(true)
            return
        }

        // Fallback: locate module APK from module ClassLoader or /proc/self/maps and load/extract libdexkit.so
        val moduleApkPath = findModuleApkPath()
            ?: error("Unable to locate module APK path for libdexkit.so fallback")
        val moduleDir = File(moduleApkPath).parentFile
        val abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
        val archFolder = when {
            abi.startsWith("arm64") -> "arm64"
            abi.startsWith("armeabi") -> "arm"
            else -> abi
        }
        if (moduleDir != null && archFolder.isNotEmpty()) {
            val extractedSysLib = File(moduleDir, "lib/$archFolder/libdexkit.so")
            if (extractedSysLib.isFile && extractedSysLib.canRead()) {
                System.load(extractedSysLib.absolutePath)
                nativeLoaded.set(true)
                logger(Log.INFO, "Loaded libdexkit.so from module lib dir", null)
                return
            }
        }

        val outDir = File(hostContext.codeCacheDir, "gc_dexkit_jni")
        outDir.mkdirs()
        val apkLen = File(moduleApkPath).length()
        val outSo = File(outDir, "libdexkit_${abi}_${apkLen}.so")
        if (!outSo.isFile || outSo.length() == 0L) {
            outDir.listFiles()?.forEach { it.delete() }
            ZipFile(moduleApkPath).use { zip ->
                val entry = Build.SUPPORTED_ABIS.firstNotNullOfOrNull { candidateAbi ->
                    zip.getEntry("lib/$candidateAbi/libdexkit.so")
                } ?: error("libdexkit.so not found inside module APK")
                val tmpSo = File(outDir, "${outSo.name}.tmp")
                zip.getInputStream(entry).use { input ->
                    tmpSo.outputStream().use { output -> input.copyTo(output) }
                }
                tmpSo.setReadOnly()
                if (!tmpSo.renameTo(outSo)) {
                    tmpSo.copyTo(outSo, overwrite = true)
                    tmpSo.delete()
                }
            }
        }
        // Android 14+ W^X dynamic code loading enforcement requires read-only permissions
        outSo.setReadOnly()
        System.load(outSo.absolutePath)
        nativeLoaded.set(true)
        logger(Log.INFO, "Extracted and loaded read-only libdexkit.so ($abi)", null)
    }

    private fun findModuleApkPath(): String? {
        val clStr = RobinDexResolver::class.java.classLoader?.toString().orEmpty()
        val regex = Regex("""(/[^\s"\]:]+dev\.nonlog\.geminicompanion[^\s"\]:]*\.apk)""")
        regex.find(clStr)?.groupValues?.getOrNull(1)?.takeIf { File(it).isFile }?.let { return it }

        return runCatching {
            File("/proc/self/maps").useLines { lines ->
                lines.mapNotNull { line -> regex.find(line)?.groupValues?.getOrNull(1) }
                    .firstOrNull { File(it).isFile }
            }
        }.getOrNull()
    }

    private fun scanHostApk(
        apkPath: String,
        hostVersionName: String,
        hostVersionCode: Long,
        fingerprint: String,
        cl: ClassLoader,
        logger: (Int, String, Throwable?) -> Unit,
    ): RobinHookMap {
        val bridge = runCatching { DexKitBridge.create(apkPath) }.getOrNull()
            ?: DexKitBridge.create(cl, false)

        return bridge.use { kit ->
            val batch = kit.batchFindClassUsingStrings {
                groups(
                    mapOf(
                        "sideNavCompose" to listOf("RobinSideNavScroll"),
                        "screenArgs" to listOf("ThreadsIaScreenV3Args(uiState="),
                        "uiState" to listOf("SideNavUiStateV3(headerItems="),
                        "sectionHeader" to listOf("SectionHeader(id="),
                        "quickLink" to listOf("QuickLink(type="),
                        "quickLinkEnum" to listOf("NEW_SUPERPROJECT", "NEW_CHAT", "NOTEBOOKS"),
                        "folderItem" to listOf("SuperprojectContent(isSelected="),
                        "threadItem" to listOf("ThreadContent(isSelected="),
                        "spacerItem" to listOf("SpacerNavItem("),
                        "settingsItem" to listOf("Settings(isSelected=", ", displayName="),
                        "quickLinkClick" to listOf("ThreadsIa: quick link click", "Unhandled quick link type: %s"),
                        "sideNavHandler" to listOf("SIDE_NAV_THREADS_ACTIONS_BOTTOM_SHEET"),
                        "longClickLambda" to listOf("SideNavActionHandlerV3#handleContentItemLongClick"),
                        "kotlinUnit" to listOf("kotlin.Unit"),
                        "mutableState" to listOf("MutableState(value=", ")@"),
                        "structuralPolicy" to listOf("StructuralEqualityPolicy"),
                        "painterIcon" to listOf("PainterIcon(painter="),
                        "resourceIcon" to listOf("ResourceIcon(resourceId="),
                        "bitmapPainter" to listOf("BitmapPainter(image="),
                        "composeThreadMenu" to listOf("SideNavSelectionHeaderAddToProjectClick"),
                        "threadActionItem" to listOf("ThreadActionItem(action="),
                        "threadActionEnum" to listOf("MOVE_TO_PROJECT", "REMOVE_FROM_PROJECT", "SHARE", "DELETE"),
                        "threadSheetFrag" to listOf(
                            "Ma-Robin-ThreadsSheet",
                            "Select button tapped in bottom sheet for threads.",
                        ),
                        "threadSheetCollector" to listOf("MoveToProject button tapped in Bottom Sheet for threads."),
                        "autoHighCoroutine" to listOf("Ma-Robin-ModeSelector", "thinkingLevel: %s, isDisabled: %s"),
                        "modeSelectorData" to listOf("ModeSelectorComposeData(modePickerConfigs="),
                        "thinkingUiModel" to listOf("ThinkingLevelUiModel(selectedLevel="),
                        "thinkingOption" to listOf("ThinkingLevelOption(id="),
                        "usageLimitsData" to listOf("UsageLimitsData(userTier="),
                        "gxuUsage" to listOf("GxuUsage(title="),
                        "mentionData" to listOf("InputMention(id="),
                        "rawMentionsData" to listOf("RawMentionsData(mentions="),
                        "mentionsLoaded" to listOf("Loaded(rawData="),
                        "mentionsCache" to listOf("Ma-Robin-MentionsCache"),
                        "listItemColors" to listOf("ListItemColors(backgroundColor="),
                    ),
                    StringMatchType.StartsWith,
                )
            }

            fun optSingle(key: String): String =
                batch[key]?.firstOrNull()?.name.orEmpty()

            fun warnSingle(key: String): String {
                val hit = batch[key]?.firstOrNull()?.name.orEmpty()
                if (hit.isEmpty()) {
                    logger(Log.WARN, "DexKit did not find '$key' — degrading that hook gracefully", null)
                }
                return hit
            }

            val sideNavComposeName = warnSingle("sideNavCompose")
            val screenArgsName = warnSingle("screenArgs")
            val uiStateName = warnSingle("uiState")
            val sectionHeaderName = warnSingle("sectionHeader")
            val quickLinkName = warnSingle("quickLink")
            val quickLinkEnumName = optSingle("quickLinkEnum").ifEmpty {
                if (quickLinkName.isNotEmpty()) {
                    runCatching {
                        Class.forName(quickLinkName, false, cl).declaredFields
                            .firstOrNull { !Modifier.isStatic(it.modifiers) && it.type.isEnum }
                            ?.type?.name.orEmpty()
                    }.getOrDefault("")
                } else {
                    ""
                }
            }.ifEmpty { warnSingle("quickLinkEnum") }
            val folderItemName = warnSingle("folderItem")
            val threadItemName = warnSingle("threadItem")
            val spacerItemName = optSingle("spacerItem")
            val settingsItemName = optSingle("settingsItem")
            val quickLinkClickName = optSingle("quickLinkClick")
            val sideNavHandlerName = batch["sideNavHandler"].orEmpty().firstOrNull { cd ->
                runCatching {
                    val c = Class.forName(cd.name, false, cl)
                    c.declaredMethods.any { m ->
                        !Modifier.isStatic(m.modifiers) &&
                            m.parameterCount == 2 &&
                            m.parameterTypes[1] == Boolean::class.javaPrimitiveType &&
                            m.returnType == Void.TYPE
                    }
                }.getOrDefault(false)
            }?.name ?: warnSingle("sideNavHandler")
            val newChatClickMethod = if (sideNavHandlerName.isNotEmpty()) {
                runCatching {
                    kit.findMethod {
                        matcher {
                            declaredClass(sideNavHandlerName)
                            paramCount(0)
                            returnType("void")
                            usingStrings("ThreadsIa: new chat click")
                        }
                    }.firstOrNull()?.methodName
                        ?: kit.findMethod {
                            matcher {
                                declaredClass(sideNavHandlerName)
                                paramCount(0)
                                returnType("void")
                                addInvoke {
                                    returnType("com.google.android.apps.search.assistant.surfaces.voice.robin.data.ChatControllerId")
                                }
                            }
                        }.firstOrNull()?.methodName.orEmpty()
                }.getOrDefault("")
            } else {
                ""
            }
            val longClickLambdaName = warnSingle("longClickLambda")

            // Resolve kotlin.Unit strictly: static self-typed singleton field
            val kotlinUnitName = batch["kotlinUnit"].orEmpty().firstOrNull { cd ->
                runCatching {
                    val c = Class.forName(cd.name, false, cl)
                    c.declaredFields.size == 1 &&
                        Modifier.isStatic(c.declaredFields[0].modifiers) &&
                        c.declaredFields[0].type == c
                }.getOrDefault(false)
            }?.name ?: runCatching {
                if (sideNavComposeName.isEmpty()) ""
                else {
                    val snc = Class.forName(sideNavComposeName, false, cl)
                    snc.declaredMethods.map { it.returnType }.first { rt ->
                        rt != Void.TYPE &&
                            rt.declaredFields.size == 1 &&
                            Modifier.isStatic(rt.declaredFields[0].modifiers) &&
                            rt.declaredFields[0].type == rt
                    }.name
                }
            }.getOrDefault("")

            val mutableStateName = optSingle("mutableState")
            val structuralPolicyName = optSingle("structuralPolicy")

            // Vector Icon Renderer chain
            val painterIconName = optSingle("painterIcon")
            val resourceIconName = optSingle("resourceIcon")
            val bitmapPainterName = optSingle("bitmapPainter")
            var androidImageBitmapName = ""
            var iconRendererClass = ""
            var iconRendererMethod = ""

            if (painterIconName.isNotEmpty() && resourceIconName.isNotEmpty() && bitmapPainterName.isNotEmpty()) {
                runCatching {
                    val painterIconCls = Class.forName(painterIconName, false, cl)
                    val iconIfaceName = painterIconCls.interfaces.first().name
                    val iconM = kit.findMethod {
                        matcher {
                            returnType("void")
                            paramTypes(iconIfaceName, null, null, resourceIconName, null, "int", "int")
                        }
                    }.firstOrNull()
                    if (iconM != null) {
                        iconRendererClass = iconM.className
                        iconRendererMethod = iconM.methodName
                    }

                    val bmpPainterCls = Class.forName(bitmapPainterName, false, cl)
                    val imgBmpIfaceName = bmpPainterCls.declaredConstructors
                        .first { it.parameterCount == 2 }
                        .parameterTypes[0].name
                    androidImageBitmapName = kit.findClass {
                        matcher {
                            addInterface(imgBmpIfaceName)
                            addMethod {
                                name("<init>")
                                paramTypes("android.graphics.Bitmap")
                            }
                        }
                    }.firstOrNull()?.name.orEmpty()
                }.onFailure { e ->
                    logger(Log.WARN, "DexKit vector icon sub-resolve warning: ${e.message}", null)
                }
            }

            val folderRowLambdaName = if (folderItemName.isEmpty()) "" else runCatching {
                val matchesCtor: (String) -> Boolean = { clsName ->
                    runCatching {
                        val c = Class.forName(clsName, false, cl)
                        c.declaredConstructors.any { ctor ->
                            ctor.parameterCount >= 4 &&
                                ctor.parameterTypes.any { it.name == folderItemName } &&
                                ctor.parameterTypes.any { it == Int::class.javaPrimitiveType }
                        }
                    }.getOrDefault(false)
                }
                val byResourceIcon = if (resourceIconName.isNotEmpty()) {
                    kit.findClass {
                        matcher {
                            addMethod {
                                name("invoke")
                                paramCount(2)
                                addInvoke {
                                    declaredClass(resourceIconName)
                                    name("<init>")
                                }
                            }
                        }
                    }.firstOrNull { cd -> matchesCtor(cd.name) }?.name
                } else {
                    null
                }
                byResourceIcon
                    ?: kit.findClass {
                        matcher {
                            addMethod {
                                name("<init>")
                                paramTypes(null, folderItemName, "int", null, "boolean", null, "int")
                            }
                        }
                    }.firstOrNull()?.name
                    ?: kit.findClass {
                        matcher {
                            addMethod {
                                name("<init>")
                                paramCount(4, 10)
                                usingEqStrings()
                            }
                            addMethod {
                                name("invoke")
                                paramCount(2)
                            }
                        }
                    }.firstOrNull { cd -> matchesCtor(cd.name) }?.name.orEmpty()
            }.getOrDefault("")

            // Compose Thread Menu & Legacy Sheet
            val composeThreadMenuClass = optSingle("composeThreadMenu").ifEmpty {
                if (sideNavComposeName.isNotEmpty()) {
                    runCatching {
                        val callees = kit.findMethod {
                            matcher { declaredClass(sideNavComposeName) }
                        }.asSequence()
                            .flatMap { it.invokes.asSequence() }
                            .map { it.className }
                            .filter { it.isNotEmpty() && !it.startsWith("java.") && !it.startsWith("android.") && !it.startsWith("kotlin.") }
                            .distinct()
                            .toList()
                        callees.firstOrNull { clsName ->
                            runCatching {
                                Class.forName(clsName, false, cl).declaredMethods.any { m ->
                                    Modifier.isStatic(m.modifiers) &&
                                        m.parameterCount >= 6 &&
                                        m.parameterTypes[0] == List::class.java &&
                                        m.parameterTypes[1] == Boolean::class.javaPrimitiveType
                                }
                            }.getOrDefault(false)
                        }.orEmpty()
                    }.getOrDefault("")
                } else {
                    ""
                }
            }
            val composeThreadMenuMethod = if (composeThreadMenuClass.isNotEmpty()) {
                runCatching {
                    Class.forName(composeThreadMenuClass, false, cl).declaredMethods.firstOrNull { m ->
                        Modifier.isStatic(m.modifiers) &&
                            m.parameterCount >= 6 &&
                            m.parameterTypes[0] == List::class.java &&
                            m.parameterTypes[1] == Boolean::class.javaPrimitiveType
                    }?.name.orEmpty()
                }.getOrDefault("")
            } else {
                ""
            }
            val threadActionItemName = optSingle("threadActionItem")
            val threadActionEnumName = optSingle("threadActionEnum")
            val composeMenuActionHandlerName = if (threadActionEnumName.isNotEmpty()) {
                runCatching {
                    kit.findMethod {
                        matcher {
                            name("invoke")
                            paramCount(2)
                            addInvoke {
                                declaredClass(threadActionEnumName)
                                name("ordinal")
                            }
                        }
                    }.firstOrNull()?.className.orEmpty()
                }.getOrDefault("")
            } else {
                ""
            }

            val threadSheetFragName = optSingle("threadSheetFrag")
            val threadSheetCollectorName = optSingle("threadSheetCollector")

            // AutoHigh (ModeSelectorViewModel + direct coroutine launcher, zero magic $cid)
            val autoHighCoroutineName = optSingle("autoHighCoroutine")
            val modeSelectorDataName = optSingle("modeSelectorData")
            val thinkingUiModelName = optSingle("thinkingUiModel")
            val thinkingOptionName = optSingle("thinkingOption")
            var thinkingSelectCoroutineName = ""
            var coroutinesLaunchClass = ""
            var coroutinesLaunchMethod = ""

            runCatching {
                val bdntClassData = kit.findClass {
                    matcher {
                        addMethod {
                            name("<init>")
                            paramTypes(MODE_SELECTOR_VM_CLASS, "java.lang.String", "int", null)
                        }
                    }
                }.firstOrNull()
                if (bdntClassData != null) {
                    thinkingSelectCoroutineName = bdntClassData.name
                    val modeVmCls = Class.forName(MODE_SELECTOR_VM_CLASS, false, cl)
                    val vmCtor = modeVmCls.declaredConstructors.maxByOrNull { it.parameterCount }!!
                    val scopeTypeName = vmCtor.parameterTypes[1].name
                    val dispTypeName = vmCtor.parameterTypes[2].name

                    val callers = kit.findMethod {
                        matcher {
                            addInvoke {
                                declaredClass(thinkingSelectCoroutineName)
                                name("<init>")
                            }
                        }
                    }
                    var launchM = callers
                        .filter { it.className != thinkingSelectCoroutineName }
                        .asSequence()
                        .flatMap { it.invokes.asSequence() }
                        .firstOrNull { inv ->
                            inv.paramTypeNames.size == 5 &&
                                inv.paramTypeNames[0] == scopeTypeName &&
                                inv.paramTypeNames[1] == dispTypeName
                        }
                    if (launchM == null) {
                        val vmMethods = kit.findMethod {
                            matcher {
                                declaredClass(MODE_SELECTOR_VM_CLASS)
                            }
                        }
                        launchM = vmMethods
                            .asSequence()
                            .flatMap { it.invokes.asSequence() }
                            .firstOrNull { inv ->
                                inv.paramTypeNames.size == 5 &&
                                    inv.paramTypeNames[0] == scopeTypeName &&
                                    inv.paramTypeNames[1] == dispTypeName
                            }
                    }
                    if (launchM != null) {
                        coroutinesLaunchClass = launchM.className
                        coroutinesLaunchMethod = launchM.methodName
                    }
                }
            }.onFailure { e ->
                logger(Log.WARN, "DexKit AutoHigh sub-resolve warning: ${e.message}", null)
            }

            // Quota & Hilt Background Refresh
            val usageLimitsDataName = optSingle("usageLimitsData")
            val gxuUsageName = optSingle("gxuUsage")
            val quotaSuccessName = if (usageLimitsDataName.isNotEmpty()) {
                runCatching {
                    kit.findClass {
                        matcher {
                            addMethod {
                                name("<init>")
                                paramTypes(usageLimitsDataName, null, null)
                            }
                        }
                    }.firstOrNull()?.name.orEmpty()
                }.getOrDefault("")
            } else {
                ""
            }

            var hiltVmMapClass = ""
            var hiltVmMapMethod = ""
            runCatching {
                val mapCandidates = kit.findMethod {
                    matcher {
                        paramCount(0)
                        usingStrings(USAGE_LIMITS_VM_CLASS)
                    }
                }
                for (mc in mapCandidates) {
                    if (mc.methodName == "<clinit>" || mc.methodName == "<init>") continue
                    val reflM = runCatching { mc.getMethodInstance(cl) }.getOrNull() ?: continue
                    if (Map::class.java.isAssignableFrom(reflM.returnType)) {
                        hiltVmMapClass = mc.className
                        hiltVmMapMethod = mc.methodName
                        break
                    }
                }
            }.onFailure { e ->
                logger(Log.WARN, "DexKit Hilt provider sub-resolve warning: ${e.message}", null)
            }

            // 6. Native @ Mentions (InputMentionsViewModel + Coordinator)
            val mentionDataName = optSingle("mentionData")
            val rawMentionsDataName = optSingle("rawMentionsData")
            val mentionsLoadedName = if (rawMentionsDataName.isNotEmpty()) {
                val rawCls = runCatching { Class.forName(rawMentionsDataName, false, cl) }.getOrNull()
                batch["mentionsLoaded"].orEmpty().firstOrNull { cd ->
                    rawCls == null || runCatching {
                        Class.forName(cd.name, false, cl).declaredFields.any {
                            !Modifier.isStatic(it.modifiers) && it.type == rawCls
                        }
                    }.getOrDefault(false)
                }?.name ?: optSingle("mentionsLoaded")
            } else {
                optSingle("mentionsLoaded")
            }
            val mentionsCacheName = runCatching {
                val vmCls = Class.forName(INPUT_MENTIONS_VM_CLASS, false, cl)
                val vmFieldTypes = vmCls.declaredFields
                    .filter { !Modifier.isStatic(it.modifiers) }
                    .map { it.type.name }
                    .toSet()
                batch["mentionsCache"].orEmpty().firstOrNull { it.name in vmFieldTypes }?.name
                    ?: optSingle("mentionsCache")
            }.getOrDefault(optSingle("mentionsCache"))

            var mentionCoordinatorClass = ""
            var mentionCoordinatorAttachMethod = ""
            var mentionCoordinatorSelectMethod = ""
            var mentionCoordinatorGetVmMethod = ""
            if (mentionDataName.isNotEmpty()) {
                runCatching {
                    val vmCls = Class.forName(INPUT_MENTIONS_VM_CLASS, false, cl)
                    val selectCandidates = buildList {
                        addAll(
                            kit.findMethod {
                                matcher {
                                    returnType("void")
                                    paramTypes(mentionDataName, MENTION_ATTACHMENT_TYPE_CLASS)
                                }
                            },
                        )
                        addAll(
                            kit.findMethod {
                                matcher {
                                    returnType("void")
                                    paramTypes(mentionDataName, MENTION_ATTACHMENT_TYPE_CLASS, "int")
                                }
                            },
                        )
                    }
                    for (cand in selectCandidates) {
                        val cls = runCatching { Class.forName(cand.className, false, cl) }.getOrNull() ?: continue
                        if (cls.isInterface) continue
                        val getVm = cls.declaredMethods.firstOrNull { m ->
                            !Modifier.isStatic(m.modifiers) &&
                                m.parameterCount == 0 &&
                                m.returnType == vmCls
                        } ?: continue
                        val attachM = cls.declaredMethods.firstOrNull { m ->
                            !Modifier.isStatic(m.modifiers) &&
                                m.returnType == Void.TYPE &&
                                m.parameterTypes.any { it.name == MENTION_SURFACE_CLASS }
                        } ?: continue
                        mentionCoordinatorClass = cls.name
                        mentionCoordinatorSelectMethod = cand.methodName
                        mentionCoordinatorAttachMethod = attachM.name
                        mentionCoordinatorGetVmMethod = getVm.name
                        break
                    }
                }.onFailure { e ->
                    logger(Log.WARN, "DexKit Mentions sub-resolve warning: ${e.message}", null)
                }
            }

            // 7. Compose ListItemColors & Pill Tint Hook (Google Blue active/running oval pill)
            val listItemColorsName = optSingle("listItemColors")
            var listItemComposableClass = ""
            var listItemComposableMethod = ""
            var modifierPaddingClass = ""
            var modifierPaddingMethod = ""
            if (listItemColorsName.isNotEmpty()) {
                runCatching {
                    val bncsCls = Class.forName(listItemColorsName, false, cl)
                    val candidates = kit.findMethod {
                        matcher {
                            returnType("void")
                            paramCount(11)
                        }
                    }
                    var matchedBndoMethod: java.lang.reflect.Method? = null
                    for (cand in candidates) {
                        val m = runCatching { cand.getMethodInstance(cl) }.getOrNull() ?: continue
                        if (Modifier.isStatic(m.modifiers) &&
                            m.parameterTypes[2] == Boolean::class.javaPrimitiveType &&
                            m.parameterTypes[3] == java.lang.Boolean::class.java &&
                            m.parameterTypes[4] == bncsCls
                        ) {
                            listItemComposableClass = cand.className
                            listItemComposableMethod = cand.methodName
                            matchedBndoMethod = m
                            break
                        }
                    }
                    if (matchedBndoMethod != null) {
                        val modifierIface = matchedBndoMethod.parameterTypes[1]
                        val listItemPaddingCls = matchedBndoMethod.parameterTypes[7]
                        val paddingValuesIface = listItemPaddingCls.declaredFields
                            .firstOrNull { !Modifier.isStatic(it.modifiers) && !it.type.isPrimitive }
                            ?.type
                        if (paddingValuesIface != null) {
                            val padCandidates = kit.findMethod {
                                matcher {
                                    returnType(modifierIface.name)
                                    paramTypes(modifierIface.name, paddingValuesIface.name)
                                }
                            }
                            for (padCand in padCandidates) {
                                val padCls = runCatching { Class.forName(padCand.className, false, cl) }.getOrNull()
                                    ?: continue
                                val fourFloatPad = padCls.declaredMethods.firstOrNull { pm ->
                                    Modifier.isStatic(pm.modifiers) &&
                                        pm.returnType == modifierIface &&
                                        pm.parameterCount == 5 &&
                                        pm.parameterTypes[0] == modifierIface &&
                                        pm.parameterTypes[1] == Float::class.javaPrimitiveType &&
                                        pm.parameterTypes[2] == Float::class.javaPrimitiveType &&
                                        pm.parameterTypes[3] == Float::class.javaPrimitiveType &&
                                        pm.parameterTypes[4] == Float::class.javaPrimitiveType
                                }
                                if (fourFloatPad != null) {
                                    modifierPaddingClass = padCls.name
                                    modifierPaddingMethod = fourFloatPad.name
                                    break
                                }
                            }
                        }
                    }
                }.onFailure { e ->
                    logger(Log.WARN, "DexKit ListItemColors sub-resolve warning: ${e.message}", null)
                }
            }

            RobinHookMap(
                fingerprint = fingerprint,
                hostVersionName = hostVersionName,
                hostVersionCode = hostVersionCode,
                sideNavComposeClass = sideNavComposeName,
                screenArgsClass = screenArgsName,
                uiStateClass = uiStateName,
                sectionHeaderClass = sectionHeaderName,
                quickLinkClass = quickLinkName,
                quickLinkEnumClass = quickLinkEnumName,
                folderItemClass = folderItemName,
                threadItemClass = threadItemName,
                spacerItemClass = spacerItemName,
                settingsItemClass = settingsItemName,
                quickLinkClickClass = quickLinkClickName,
                sideNavHandlerClass = sideNavHandlerName,
                newChatClickMethod = newChatClickMethod,
                longClickLambdaClass = longClickLambdaName,
                kotlinUnitClass = kotlinUnitName,
                mutableStateClass = mutableStateName,
                structuralPolicyClass = structuralPolicyName,
                painterIconClass = painterIconName,
                resourceIconClass = resourceIconName,
                bitmapPainterClass = bitmapPainterName,
                androidImageBitmapClass = androidImageBitmapName,
                iconRendererClass = iconRendererClass,
                iconRendererMethod = iconRendererMethod,
                folderRowLambdaClass = folderRowLambdaName,
                composeThreadMenuClass = composeThreadMenuClass,
                composeThreadMenuMethod = composeThreadMenuMethod,
                threadActionItemClass = threadActionItemName,
                threadActionEnumClass = threadActionEnumName,
                composeMenuActionHandlerClass = composeMenuActionHandlerName,
                threadSheetFragClass = threadSheetFragName,
                threadSheetCollectorClass = threadSheetCollectorName,
                autoHighCoroutineClass = autoHighCoroutineName,
                modeSelectorDataClass = modeSelectorDataName,
                thinkingUiModelClass = thinkingUiModelName,
                thinkingOptionClass = thinkingOptionName,
                thinkingSelectCoroutineClass = thinkingSelectCoroutineName,
                coroutinesLaunchClass = coroutinesLaunchClass,
                coroutinesLaunchMethod = coroutinesLaunchMethod,
                usageLimitsDataClass = usageLimitsDataName,
                gxuUsageClass = gxuUsageName,
                quotaSuccessClass = quotaSuccessName,
                hiltVmMapClass = hiltVmMapClass,
                hiltVmMapMethod = hiltVmMapMethod,
                mentionCoordinatorClass = mentionCoordinatorClass,
                mentionCoordinatorAttachMethod = mentionCoordinatorAttachMethod,
                mentionCoordinatorSelectMethod = mentionCoordinatorSelectMethod,
                mentionCoordinatorGetVmMethod = mentionCoordinatorGetVmMethod,
                mentionDataClass = mentionDataName,
                rawMentionsDataClass = rawMentionsDataName,
                mentionsLoadedClass = mentionsLoadedName,
                mentionsCacheClass = mentionsCacheName,
                listItemColorsClass = listItemColorsName,
                listItemComposableClass = listItemComposableClass,
                listItemComposableMethod = listItemComposableMethod,
                modifierPaddingClass = modifierPaddingClass,
                modifierPaddingMethod = modifierPaddingMethod,
            )
        }
    }

    private val threadRunningBoolRegex = Regex(
        """(?i)\b\w*(?:running|inProgress|in_progress|loading|generating|streaming|pending|busy|progress|activeTask|active_task)\w*\s*=\s*true\b""",
    )
    private val threadRunningEnumRegex = Regex(
        """(?i)\w*(?:status|state)\s*=\s*(?:RUNNING|IN_PROGRESS|LOADING|GENERATING|STREAMING|EXECUTING|WORKING|PENDING)\b""",
    )
    private val protoRunningBoolRegex = Regex(
        """(?i)\b(?:is_running|in_progress|is_in_progress|is_loading|is_generating|has_running_task|has_active_task|show_progress)\s*[:=]\s*true\b""",
    )
    private val protoRunningEnumRegex = Regex(
        """(?i)\b(?:IN_PROGRESS|GENERATING|STREAMING|EXECUTING|TASK_RUNNING|RESPONSE_IN_PROGRESS)\b""",
    )

    fun detectThreadRunning(threadItemToString: String, gtglToString: String): Boolean {
        if (threadItemToString.isNotEmpty() &&
            (threadRunningBoolRegex.containsMatchIn(threadItemToString) ||
                threadRunningEnumRegex.containsMatchIn(threadItemToString))
        ) {
            return true
        }
        if (gtglToString.isNotEmpty() &&
            (protoRunningBoolRegex.containsMatchIn(gtglToString) ||
                protoRunningEnumRegex.containsMatchIn(gtglToString))
        ) {
            return true
        }
        return false
    }
}
