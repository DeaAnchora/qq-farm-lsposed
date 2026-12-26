package io.github.deaanchora.qqfarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivityMonitorTest {
    private val farm = ActivityEntry("1", 1, "签到", 103, true)
    private val ranch = ActivityEntry("2", 2, "牧场节", 135, false)

    @Test fun deduplicatesAcrossScenesAndReports() {
        val batch = listOf(farm, farm.copy(scene = 2), ranch, ranch)
        assertEquals(listOf(farm, ranch), ActivityMonitor.diffNewActivities(emptySet(), batch))
        assertEquals(listOf(ranch), ActivityMonitor.diffNewActivities(setOf("1"), batch))
        val known = ActivityMonitor.updatedIds(emptySet(), batch).toSet()
        assertTrue(ActivityMonitor.diffNewActivities(known, batch).isEmpty())
    }

    @Test fun retainsFiveHundredMostRecentlySeenIds() {
        val known = (1..500).map { it.toString() }.toSet()
        val next = ActivityMonitor.updatedIds(known, listOf(farm, ranch.copy(id = "501")))
        assertEquals(500, next.size)
        assertEquals(listOf("1", "501"), next.takeLast(2))
        assertFalse("2" in next)
    }

    @Test fun describesSceneAndSupport() {
        assertEquals("[农场] 签到（已自动适配）", farm.summary())
        assertEquals("[牧场] 牧场节（待适配 body=135）", ranch.summary())
    }

    @Test fun onlyQqCanReport() {
        assertTrue(allowedBridgeCaller("activity_report", C.QQ_PKG))
        for (caller in listOf(null, "", FreeformRules.PN, "other")) {
            assertFalse(allowedBridgeCaller("activity_report", caller))
        }
    }

    @Test fun broadcastActionAndPayloadBoundsAreStable() {
        assertEquals("io.github.deaanchora.qqfarm.ACTION_REPORT_ACTIVITIES", ActivityMonitor.ACTION_REPORT_ACTIVITIES)
        assertEquals("activities_json", ActivityMonitor.EXTRA_ACTIVITIES_JSON)
        assertTrue(ActivityMonitor.isValidReportPayload("[]"))
        assertFalse(ActivityMonitor.isValidReportPayload(null))
        assertFalse(ActivityMonitor.isValidReportPayload(""))
        assertFalse(ActivityMonitor.isValidReportPayload("["))
        assertFalse(ActivityMonitor.isValidReportPayload("x".repeat(ActivityMonitor.MAX_CHARS + 1)))
    }

    @Test fun sevenTapsRequireShortGaps() {
        val taps = UnlockTaps()
        assertEquals(1, taps.tap(0))
        assertEquals(2, taps.tap(1500))
        for (n in 1..7) assertEquals(n, taps.tap(3000L + n))
        assertEquals(1, taps.tap(3008))
    }
}
