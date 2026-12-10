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
}
