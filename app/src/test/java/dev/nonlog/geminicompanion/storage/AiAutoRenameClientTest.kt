package dev.nonlog.geminicompanion.storage

import dev.nonlog.geminicompanion.model.CompanionSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiAutoRenameClientTest {

    @Test
    fun defaultModelIsGeminiFlashLiteLatest() {
        val def = CompanionSettings()
        assertEquals("gemini-flash-lite-latest", def.autoRenameModel)
        assertEquals("gemini-flash-lite-latest", def.normalizedAutoRenameModel)
        assertFalse(def.hasValidAutoRename)

        val roundTrip = CompanionSettings.fromJsonString(
            def.copy(
                autoRenameEnabled = true,
                autoRenameApiKey = "AIza-test",
                autoRenameModel = "",
            ).toJsonString()
        )
        assertTrue(roundTrip.hasValidAutoRename)
        assertEquals("gemini-flash-lite-latest", roundTrip.normalizedAutoRenameModel)
    }

    @Test
    fun resolveEndpointSupportsNativeGeminiAndOpenAi() {
        val epGemini = AiAutoRenameClient.resolveEndpoint("", "gemini-flash-lite-latest", "AIza-123")
        assertEquals(AiAutoRenameClient.ApiMode.GEMINI, epGemini.mode)
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-flash-lite-latest:generateContent?key=AIza-123",
            epGemini.url,
        )

        val epOpenAi = AiAutoRenameClient.resolveEndpoint("https://api.example.com/v1", "gemini-flash-lite-latest", "sk-abc")
        assertEquals(AiAutoRenameClient.ApiMode.OPENAI, epOpenAi.mode)
        assertEquals("https://api.example.com/v1/chat/completions", epOpenAi.url)
    }

    @Test
    fun shouldAutoRenameDetectsFirstPromptAndPreservesGoodTitles() {
        assertTrue(
            AiAutoRenameClient.shouldAutoRenameTitle(
                "会话压缩摘要（ColorOSNative）1. 仓...",
                "会话压缩摘要（ColorOSNative）1. 仓库路径与当前提交状态",
            )
        )
        assertTrue(
            AiAutoRenameClient.shouldAutoRenameTitle(
                "帮我排查 OnePlus 12 连接超时",
                "@Executor @Gemini Dev 帮我排查 OnePlus 12 连接超时的问题",
            )
        )
        assertTrue(AiAutoRenameClient.shouldAutoRenameTitle("New chat", "帮我写脚本"))
        assertTrue(AiAutoRenameClient.shouldAutoRenameTitle("@Executor 检查日志", "检查日志"))
        assertFalse(
            AiAutoRenameClient.shouldAutoRenameTitle(
                "Gemini Companion 自动重命名方案",
                "对，我遇到的全是首 prompt 作为标题，那我就选 ai 方案吧，默认模型 id 使用 gemini-flash-lite-latest",
            )
        )
    }

    @Test
    fun sanitizeGeneratedTitleStripsQuotesPrefixesAndThinkTags() {
        assertEquals(
            "OnePlus 12 无线 ADB 排查",
            AiAutoRenameClient.sanitizeGeneratedTitle("<think>hmm</think>\n标题：「OnePlus 12 无线 ADB 排查。」"),
        )
        assertEquals("sparkle", dev.nonlog.geminicompanion.model.ProjectIconCatalog.specFor("sparkle").key)
    }
}
