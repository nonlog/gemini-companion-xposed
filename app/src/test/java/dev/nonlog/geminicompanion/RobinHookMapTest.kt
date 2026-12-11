package dev.nonlog.geminicompanion

import dev.nonlog.geminicompanion.xposed.RobinDexResolver
import dev.nonlog.geminicompanion.xposed.RobinHookMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RobinHookMapTest {

    @Test
    fun roundTripJsonPreservesAllResolvedSymbols() {
        val original = RobinHookMap(
            fingerprint = "301846078:1796409420000:277113216:1796409420000:s1",
            hostVersionName = "17.81.17.ve.arm64",
            hostVersionCode = 301846078L,
            sideNavComposeClass = "clpm",
            screenArgsClass = "cloc",
            uiStateClass = "clnj",
            sectionHeaderClass = "clna",
            quickLinkClass = "clmz",
            quickLinkEnumClass = "clmy",
            folderItemClass = "clng",
            threadItemClass = "clnh",
            spacerItemClass = "clne",
            settingsItemClass = "clnc",
            quickLinkClickClass = "clnp",
            sideNavHandlerClass = "cllx",
            longClickLambdaClass = "clmb",
            kotlinUnitClass = "hxsm",
            mutableStateClass = "hvn",
            structuralPolicyClass = "hwg",
            painterIconClass = "blys",
            resourceIconClass = "blyt",
            bitmapPainterClass = "iuc",
            androidImageBitmapClass = "ion",
            iconRendererClass = "blzx",
            iconRendererMethod = "h",
            folderRowLambdaClass = "clum",
            composeThreadMenuClass = "clur",
            composeThreadMenuMethod = "s",
            threadActionItemClass = "clhv",
            threadActionEnumClass = "clhu",
            composeMenuActionHandlerClass = "clns",
            threadSheetFragClass = "clid",
            threadSheetCollectorClass = "clig",
            autoHighCoroutineClass = "bdnr",
            modeSelectorDataClass = "bdnp",
            thinkingUiModelClass = "bdsu",
            thinkingOptionClass = "bdst",
            thinkingSelectCoroutineClass = "bdnt",
            coroutinesLaunchClass = "hyfx",
            coroutinesLaunchMethod = "n",
            usageLimitsDataClass = "clyy",
            gxuUsageClass = "clyu",
            quotaSuccessClass = "clyi",
            hiltVmMapClass = "xtx",
            hiltVmMapMethod = "aS",
        )

        val json = original.toJsonString()
        val restored = RobinHookMap.fromJsonString(json)
        assertNotNull(restored)
        assertEquals(original, restored)
    }

    @Test
    fun mismatchedSchemaVersionReturnsNull() {
        val raw = """{"schemaVersion":999,"fingerprint":"abc"}"""
        assertNull(RobinHookMap.fromJsonString(raw))
    }

    @Test
    fun processFilterSkipsNonUiProcesses() {
        assertTrue(RobinDexResolver.isRobinEligibleProcess(""))
        assertTrue(RobinDexResolver.isRobinEligibleProcess("com.google.android.googlequicksearchbox"))
        assertTrue(RobinDexResolver.isRobinEligibleProcess("com.google.android.googlequicksearchbox:search"))
        assertFalse(RobinDexResolver.isRobinEligibleProcess("com.google.android.googlequicksearchbox:interactor"))
        assertFalse(RobinDexResolver.isRobinEligibleProcess("com.google.android.googlequicksearchbox:ukt"))
    }

    @Test
    fun detectThreadRunningRecognizesNativeThreadAndProtoStates() {
        assertTrue(
            RobinDexResolver.detectThreadRunning(
                "ThreadContent(isSelected=true, conversation=..., isImported=false, conversationState=RUNNING, isOfflineScheduled=false, hasDraft=false)",
                "",
            ),
        )
        assertTrue(
            RobinDexResolver.detectThreadRunning(
                "ThreadContent(isSelected=true, thread=..., isInProgress=true, isPinned=false)",
                "",
            ),
        )
        assertTrue(
            RobinDexResolver.detectThreadRunning(
                "ThreadContent(isSelected=false, thread=..., isLoading=true)",
                "",
            ),
        )
        assertTrue(
            RobinDexResolver.detectThreadRunning(
                "ThreadContent(isSelected=false, thread=...)",
                "id: \"c_123\" task_state: IN_PROGRESS",
            ),
        )
        assertFalse(
            RobinDexResolver.detectThreadRunning(
                "ThreadContent(isSelected=true, thread=..., isInProgress=false, isPinned=true)",
                "id: \"c_123\" title: \"Idle chat\"",
            ),
        )
    }

    @Test
    fun extractOnLoadMoreTokenParsesThreadsIaScreenV3Args() {
        val sample = "ThreadsIaScreenV3Args(uiState=cnil@1, enablePullToRefresh=true, onLoadMore=cniy@7f3a12, onToggleSection=cnjf@9a1b)"
        assertEquals("cniy@7f3a12", RobinDexResolver.extractOnLoadMoreToken(sample))
        assertNull(RobinDexResolver.extractOnLoadMoreToken("ThreadsIaScreenV3Args(uiState=cnil@1)"))
    }

    @Test
    fun detectVanishedThreadIdsHandlesDeletionsWithoutPaginationFalsePositives() {
        // 1. Standard deletion while paginated (list shrinks by 1)
        assertEquals(
            setOf("b"),
            RobinDexResolver.detectVanishedThreadIds(
                prevOrderedIds = listOf("a", "b", "c", "d"),
                curIds = setOf("a", "c", "d"),
                hasLoaderTail = true,
            ),
        )
        // 2. New chat pushes last item off paginated page -> NOT treated as deleted
        assertEquals(
            emptySet<String>(),
            RobinDexResolver.detectVanishedThreadIds(
                prevOrderedIds = listOf("a", "b", "c", "d"),
                curIds = setOf("new1", "a", "b", "c"),
                hasLoaderTail = true,
            ),
        )
        // 3. Middle deletion with tail backfill while paginated -> still detected
        assertEquals(
            setOf("b"),
            RobinDexResolver.detectVanishedThreadIds(
                prevOrderedIds = listOf("a", "b", "c", "d"),
                curIds = setOf("a", "c", "d", "e"),
                hasLoaderTail = true,
            ),
        )
        // 4. Pagination reset (60 -> 20) -> ignored
        val prev60 = (1..60).map { "c_$it" }
        val cur20 = (1..20).map { "c_$it" }.toSet()
        assertEquals(
            emptySet<String>(),
            RobinDexResolver.detectVanishedThreadIds(prev60, cur20, hasLoaderTail = true),
        )
        // 5. Account switch race (all IDs replaced) -> ignored
        assertEquals(
            emptySet<String>(),
            RobinDexResolver.detectVanishedThreadIds(
                prevOrderedIds = listOf("a", "b", "c", "d"),
                curIds = setOf("x", "y", "z", "w"),
                hasLoaderTail = false,
            ),
        )
        // 6. Full history loaded (no loader tail) -> tail deletion detected even with concurrent new chat
        assertEquals(
            setOf("d"),
            RobinDexResolver.detectVanishedThreadIds(
                prevOrderedIds = listOf("a", "b", "c", "d"),
                curIds = setOf("new1", "a", "b", "c"),
                hasLoaderTail = false,
            ),
        )
    }

    @Test
    fun parseTikTokAccountEmailsDecodesAccountDataPbWireFormat() {
        fun encodeVarint(v: Long): ByteArray {
            val out = ArrayList<Byte>()
            var n = v
            while (true) {
                if ((n and 0x7FL.inv()) == 0L) {
                    out.add(n.toByte())
                    break
                } else {
                    out.add(((n and 0x7FL) or 0x80L).toByte())
                    n = n ushr 7
                }
            }
            return out.toByteArray()
        }

        fun ldField(fieldNum: Int, payload: ByteArray): ByteArray {
            val tag = encodeVarint(((fieldNum shl 3) or 2).toLong())
            val len = encodeVarint(payload.size.toLong())
            return tag + len + payload
        }

        fun varintField(fieldNum: Int, value: Long): ByteArray {
            val tag = encodeVarint(((fieldNum shl 3) or 0).toLong())
            return tag + encodeVarint(value)
        }

        val info1 = ldField(1, "111".toByteArray()) + ldField(2, "Alice".toByteArray()) + ldField(3, "Alice@Gmail.com".toByteArray())
        val rec1 = varintField(1, 2) + ldField(2, info1)
        val entry1 = varintField(1, 2) + ldField(2, rec1)

        val info2 = ldField(1, "222".toByteArray()) + ldField(2, "Bob".toByteArray()) + ldField(3, "bob.alt@example.com".toByteArray())
        val rec2 = varintField(1, 47) + ldField(2, info2)
        val entry2 = varintField(1, 47) + ldField(2, rec2)

        val pb = varintField(1, 90) + ldField(2, entry1) + ldField(2, entry2)
        val map = RobinDexResolver.parseTikTokAccountEmails(pb)
        assertEquals(mapOf("2" to "alice@gmail.com", "47" to "bob.alt@example.com"), map)
    }
}
