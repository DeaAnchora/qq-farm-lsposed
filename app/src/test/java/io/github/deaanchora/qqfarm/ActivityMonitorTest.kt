package io.github.deaanchora.qqfarm

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivityMonitorTest {
    private val farm = ActivityEntry("1", 1, "签到", 103, true)
    private val ranch = ActivityEntry("2", 2, "牧场节", 135, false)
    private val restaurant = ActivityEntry("5", 3, "餐厅相聚", 131, true)
    private val passive = ActivityEntry("3", 1, "随机掉落", 117, false, noAuto = true)
    private val unknownNoBody = ActivityEntry("4", 2, "神秘活动", 0, false, noAuto = false)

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
        assertEquals("[餐厅] 餐厅相聚（已自动适配）", restaurant.summary())
        assertEquals("[农场] 随机掉落（无需自动）", passive.summary())
        assertEquals("[牧场] 神秘活动（待适配）", unknownNoBody.summary())
        assertEquals(
            "[农场] 签到（已自动适配）",
            farm.copy(noAuto = true).summary()
        )
    }

    @Test fun parsesAndPersistsNoAutoFlag() {
        val raw = JSONArray()
            .put(JSONObject().put("id", "10").put("scene", 1).put("name", "免费商店").put("bodyTag", 102).put("supported", true).put("noAuto", false))
            .put(JSONObject().put("id", "11").put("scene", 1).put("name", "祈愿池").put("bodyTag", 133).put("supported", false).put("noAuto", true))
            .put(JSONObject().put("id", "12").put("scene", 2).put("name", "旧格式活动").put("bodyTag", 199).put("supported", false))
            .put(JSONObject().put("id", "13").put("scene", 3).put("name", "餐厅开业").put("bodyTag", 131).put("supported", true))
            .put(JSONObject().put("id", "14").put("scene", 4).put("name", "未知场景").put("bodyTag", 103).put("supported", true))
        val parsed = ActivityMonitor.entries(raw)
        assertEquals(4, parsed.size)
        assertFalse(parsed[0].noAuto)
        assertTrue(parsed[1].noAuto)
        assertEquals("[农场] 祈愿池（无需自动）", parsed[1].summary())
        assertFalse(parsed[2].noAuto)
        assertEquals("[牧场] 旧格式活动（待适配 body=199）", parsed[2].summary())
        assertEquals(3, parsed[3].scene)
        assertEquals("[餐厅] 餐厅开业（已自动适配）", parsed[3].summary())

        val persisted = ActivityMonitor.serializeEntries(parsed)
        assertEquals(false, persisted.getJSONObject(0).getBoolean("noAuto"))
        assertEquals(true, persisted.getJSONObject(1).getBoolean("noAuto"))
        assertEquals(false, persisted.getJSONObject(2).getBoolean("noAuto"))
        assertEquals(parsed, ActivityMonitor.entries(persisted))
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
