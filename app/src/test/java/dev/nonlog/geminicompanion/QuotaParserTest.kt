package dev.nonlog.geminicompanion

import dev.nonlog.geminicompanion.model.QuotaParser
import dev.nonlog.geminicompanion.model.QuotaSnapshot
import dev.nonlog.geminicompanion.model.QuotaWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuotaParserTest {

    @Test
    fun parsesGraphqlUsagePayload() {
        val raw = ")]}'\n" + """
            [
              {
                "data": {
                  "viewer": {
                    "rpcs": {
                      "getUsageInfo": {
                        "subscriptionTier": "TIER_ULTRA",
                        "pools": [
                          { "poolType": "GXU_FIVE_HOURLY", "percentageUsed": 0.12, "gxu": { "windowRefreshesAt": "2026-12-04T04:30:00Z" } },
                          { "poolType": "GXU_WEEKLY", "percentageUsed": 0.04, "gxu": { "windowRefreshesAt": "2026-12-08T11:30:00Z" } }
                        ]
                      }
                    }
                  }
                }
              }
            ]
        """.trimIndent()

        val snap = QuotaParser.parseGraphqlResponse(raw)
        assertNotNull(snap)
        assertEquals("TIER_ULTRA", snap!!.tier)
        assertEquals(12, snap.fiveHour?.usedPct)
        assertEquals(88, snap.fiveHour?.remainingPct)
        assertEquals(4, snap.weekly?.usedPct)
        assertEquals(96, snap.weekly?.remainingPct)
    }

    @Test
    fun parsesNativeAndroidUsageScreenLines() {
        val lines = listOf(
            "Usage limits",
            "ULTRA",
            "Updated just now",
            "Current usage",
            "12% used",
            "Resets at 04:30",
            "Weekly limit",
            "Resets December 8 at 11:30",
            "4% used",
        )
        val snap = QuotaParser.parseNativeUsageLines(lines)
        assertNotNull(snap)
        assertEquals("ULTRA", snap!!.tier)
        assertEquals(12, snap.fiveHour?.usedPct)
        assertEquals("Resets at 04:30", snap.fiveHour?.resetLabel)
        assertEquals(4, snap.weekly?.usedPct)
        assertEquals("Resets December 8 at 11:30", snap.weekly?.resetLabel)
    }

    @Test
    fun rejectsStaleQuotaRollbackWithinSameResetWindow() {
        val baseReset5h = 1_800_000_000_000L
        val baseReset7d = 1_800_500_000_000L
        val current = QuotaSnapshot(
            tier = "ULTRA",
            fiveHour = QuotaWindow(usedPct = 72, resetAtMs = baseReset5h),
            weekly = QuotaWindow(usedPct = 10, resetAtMs = baseReset7d),
            fetchedAtMs = 1_799_990_000_000L,
            source = "native_viewmodel",
        )
        val staleRollback = current.copy(
            fiveHour = QuotaWindow(usedPct = 66, resetAtMs = baseReset5h),
            fetchedAtMs = current.fetchedAtMs + 60_000L,
        )
        val newerHigher = current.copy(
            fiveHour = QuotaWindow(usedPct = 75, resetAtMs = baseReset5h),
            fetchedAtMs = current.fetchedAtMs + 60_000L,
        )
        val realWindowReset = current.copy(
            fiveHour = QuotaWindow(usedPct = 0, resetAtMs = baseReset5h + 5 * 3_600_000L),
            fetchedAtMs = current.fetchedAtMs + 3_600_000L,
        )
        val olderWindow = current.copy(
            fiveHour = QuotaWindow(usedPct = 80, resetAtMs = baseReset5h - 3_600_000L),
            fetchedAtMs = current.fetchedAtMs + 60_000L,
        )
        val pollutedTier0 = QuotaSnapshot(
            tier = "TIER0",
            fiveHour = QuotaWindow(usedPct = 0, resetAtMs = baseReset5h),
            weekly = QuotaWindow(usedPct = 0, resetAtMs = baseReset7d),
            fetchedAtMs = current.fetchedAtMs + 60_000L,
        )

        assertFalse(QuotaSnapshot.shouldAcceptUpdate(current, staleRollback))
        assertTrue(QuotaSnapshot.shouldAcceptUpdate(current, newerHigher))
        assertTrue(QuotaSnapshot.shouldAcceptUpdate(current, realWindowReset))
        assertFalse(QuotaSnapshot.shouldAcceptUpdate(current, olderWindow))
        assertFalse(QuotaSnapshot.shouldAcceptUpdate(current, pollutedTier0))
    }
}
