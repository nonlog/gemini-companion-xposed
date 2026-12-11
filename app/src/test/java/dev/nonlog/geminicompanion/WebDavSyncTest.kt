package dev.nonlog.geminicompanion

import dev.nonlog.geminicompanion.model.CompanionSettings
import dev.nonlog.geminicompanion.storage.WebDavSyncClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebDavSyncTest {

    @Test
    fun buildTargetUrl_normalizesSlashesAndDefaultPath() {
        assertEquals(
            "https://dav.example.com/dav/gemini-projects.json",
            WebDavSyncClient.buildTargetUrl("https://dav.example.com/dav/", "/gemini-projects.json"),
        )
        assertEquals(
            "https://dav.example.com/gemini-projects.json",
            WebDavSyncClient.buildTargetUrl("https://dav.example.com", ""),
        )
        assertEquals(
            "https://dav.example.com/dav/gemini-projects.alice_gmail.com.json",
            WebDavSyncClient.buildTargetUrl("https://dav.example.com/dav/", "gemini-projects.json", "Alice@Gmail.com"),
        )
        assertEquals("", WebDavSyncClient.buildTargetUrl("   ", "gemini-projects.json"))
    }

    @Test
    fun buildBasicAuthHeader_encodesCredentials() {
        assertNull(WebDavSyncClient.buildBasicAuthHeader("", ""))
        assertEquals("Basic dXNlcjpwYXNz", WebDavSyncClient.buildBasicAuthHeader("user", "pass"))
    }

    @Test
    fun companionSettings_roundTripsReplaceNotebooksAndWebDav() {
        val original = CompanionSettings(
            replaceNotebooks = false,
            webdavEnabled = true,
            webdavUrl = "https://dav.example.com/dav",
            webdavUsername = "adam",
            webdavPassword = "secret",
            webdavPath = "sync/projects.json",
            webdavAutoSync = false,
            webdavLastSyncAt = 1733280000000L,
        )
        val restored = CompanionSettings.fromJsonString(original.toJsonString())
        assertFalse(restored.replaceNotebooks)
        assertTrue(restored.hasValidWebDav)
        assertEquals("https://dav.example.com/dav", restored.webdavUrl)
        assertEquals("adam", restored.webdavUsername)
        assertEquals("secret", restored.webdavPassword)
        assertEquals("sync/projects.json", restored.webdavPath)
        assertFalse(restored.webdavAutoSync)
        assertEquals(1733280000000L, restored.webdavLastSyncAt)
    }

    @Test
    fun companionSettings_autoThinkingLevelAndLegacyMigration() {
        val med = CompanionSettings(autoThinkingLevel = CompanionSettings.LEVEL_MEDIUM)
        val restoredMed = CompanionSettings.fromJsonString(med.toJsonString())
        assertEquals(CompanionSettings.LEVEL_MEDIUM, restoredMed.normalizedThinkingLevel)
        assertTrue(restoredMed.autoHighEnabled)

        val legacyOff = CompanionSettings.fromJsonString("""{"autoHighEnabled":false}""")
        assertEquals(CompanionSettings.LEVEL_OFF, legacyOff.normalizedThinkingLevel)
        assertFalse(legacyOff.autoHighEnabled)

        val legacyOn = CompanionSettings.fromJsonString("""{"autoHighEnabled":true}""")
        assertEquals(CompanionSettings.LEVEL_HIGH, legacyOn.normalizedThinkingLevel)
        assertTrue(legacyOn.autoHighEnabled)
    }
}
