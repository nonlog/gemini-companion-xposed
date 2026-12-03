package dev.nonlog.geminicompanion

import dev.nonlog.geminicompanion.model.QuotaParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
}
