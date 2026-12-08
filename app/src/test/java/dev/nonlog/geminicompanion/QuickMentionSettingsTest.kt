package dev.nonlog.geminicompanion

import dev.nonlog.geminicompanion.model.CompanionSettings
import dev.nonlog.geminicompanion.model.QuickMentionPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickMentionSettingsTest {

    @Test
    fun defaultPresetsAndJsonRoundTrip() {
        val defaults = CompanionSettings()
        assertTrue(defaults.quickMentionEnabled)
        assertEquals(
            listOf(
                listOf("Executor", "Gemini Dev"),
                listOf("Executor"),
                listOf("Gemini Dev"),
            ),
            defaults.normalizedQuickMentionPresets.map { it.tools },
        )

        val custom = defaults.copy(
            quickMentionEnabled = false,
            quickMentionPresets = listOf(
                QuickMentionPreset("both", "双开", listOf("Executor", "Gemini Dev")),
                QuickMentionPreset("drive", "Drive", listOf("@Google Drive")),
            ),
        )
        val restored = CompanionSettings.fromJsonString(custom.toJsonString())
        assertFalse(restored.quickMentionEnabled)
        assertEquals(listOf("双开", "Drive"), restored.normalizedQuickMentionPresets.map { it.label })
        assertEquals(
            listOf(listOf("Executor", "Gemini Dev"), listOf("Google Drive")),
            restored.normalizedQuickMentionPresets.map { it.tools },
        )
    }

    @Test
    fun parseAndFormatQuickMentionPresetsText() {
        val parsed = CompanionSettings.parseQuickMentionPresetsText(
            """
            双开：@Executor，@Gemini Dev
            Only Exec: Executor
            @Google Drive + @Gmail
            """.trimIndent(),
        )
        assertEquals(3, parsed.size)
        assertEquals("双开", parsed[0].label)
        assertEquals(listOf("Executor", "Gemini Dev"), parsed[0].tools)
        assertEquals(listOf("Executor"), parsed[1].tools)
        assertEquals("Google Drive + Gmail", parsed[2].label)
        assertEquals(listOf("Google Drive", "Gmail"), parsed[2].tools)

        val formatted = CompanionSettings.formatQuickMentionPresetsText(parsed)
        assertEquals(
            "双开: Executor, Gemini Dev\nOnly Exec: Executor\nGoogle Drive + Gmail: Google Drive, Gmail",
            formatted,
        )
    }

    @Test
    fun filterPendingMentionToolsDeduplicatesAttachedMentions() {
        val (pending1, skipped1) = CompanionSettings.filterPendingMentionTools(
            listOf("Executor", "Gemini Dev"),
            "@Executor 帮我查一下配置",
        )
        assertEquals(listOf("Gemini Dev"), pending1)
        assertEquals(listOf("Executor"), skipped1)

        val (pending2, skipped2) = CompanionSettings.filterPendingMentionTools(
            listOf("Executor", "Gemini Dev"),
            "@Executor @Gemini Dev",
        )
        assertTrue(pending2.isEmpty())
        assertEquals(listOf("Executor", "Gemini Dev"), skipped2)
    }
}
