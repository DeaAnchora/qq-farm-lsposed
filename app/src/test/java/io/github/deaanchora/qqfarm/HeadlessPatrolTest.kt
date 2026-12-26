package io.github.deaanchora.qqfarm

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HeadlessPatrolTest {
    @Test fun audioRequiresDedicatedDisplayOrLiveMatchingPatrol() {
        val name = HeadlessDisplayHelper.VIRTUAL_DISPLAY_NAME
        fun check(id: Int?, label: String?, patrol: Int?, start: Long = 1L) =
            HeadlessAudioMute.isHeadlessDisplay(id, label, patrol, start, 180_001L)
        assertFalse(check(null, name, 7, 2L))
        assertFalse(check(0, name, 0, 2L))
        assertTrue(check(7, name, null))
        assertFalse(check(7, "external", null))
        assertFalse(check(7, "external", 8, 2L))
        assertTrue(check(7, "external", 7, 2L))
        assertFalse(check(7, "external", 7))
    }

    @Test fun audioTransitionsCombineDisplayAndSessionWithoutDuplicates() {
        val events = mutableListOf<Boolean>()
        val state = MuteState { events.add(it) }
        state.display(7, true)
        state.setHeadlessSession(true)
        state.display(8, false)
        assertTrue(state.shouldMute())
        state.setHeadlessSession(false)
        state.setHeadlessSession(false)
        assertEquals(listOf(true, false), events)
        state.setHeadlessSession(true)
        state.display(7, true)
        state.display(0, true)
        assertFalse(state.shouldMute())
        state.clear()
        state.display(7, true)
        state.setHeadlessSession(true)
        state.clear()
        state.clear()
        assertFalse(state.shouldMute())
        assertEquals(listOf(true, false, true, false, true, false), events)
    }

    @get:Rule val temp = TemporaryFolder()

    @Test fun freezeFilesIncludeUidAndAllDirectPids() {
        val tempRoot = temp.root
        val uidDir = temp.newFolder("uid_10387")
        val uidFlag = uidDir.resolve("cgroup.freeze").apply { writeText("0") }
        val first = temp.newFolder("uid_10387", "pid_123").resolve("cgroup.freeze").apply { writeText("1") }
        val second = temp.newFolder("uid_10387", "pid_456").resolve("cgroup.freeze").apply { writeText("0") }

        val files = HostFreezeGuard.cgroupFreezeFiles(10387, listOf(tempRoot))
        assertEquals(setOf(uidFlag, first, second), files.toSet())
        assertTrue(files.any { HostFreezeGuard.isFrozenText(it.readText()) })
    }

    @Test fun freezeFilesIgnoreOtherUidsAndNonPidDirectories() {
        val tempRoot = temp.root
        val uidDir = temp.newFolder("uid_10387")
        val uidFlag = uidDir.resolve("cgroup.freeze").apply { writeText("0") }
        uidDir.resolve("pid_123").createNewFile()
        temp.newFolder("uid_10387", "other").resolve("cgroup.freeze").writeText("1")
        temp.newFolder("uid_10388", "pid_456").resolve("cgroup.freeze").writeText("1")
        tempRoot.resolve("uid_10388/cgroup.freeze").writeText("1")

        assertEquals(listOf(uidFlag), HostFreezeGuard.cgroupFreezeFiles(10387, listOf(tempRoot)))
    }

    @Test fun completionRunsOnceAcrossWorkerAndCleanup() {
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val done = Freeform.once { calls.incrementAndGet() }
        assertEquals(0, calls.get())
        val worker = kotlin.concurrent.thread { done() }
        done()
        worker.join()
        done()
        assertEquals(1, calls.get())
    }

    @Test fun throwingCompletionIsNotRetried() {
        var calls = 0
        val done = Freeform.once { calls++; error("failed") }
        assertTrue(runCatching { done() }.isFailure)
        done()
        assertEquals(1, calls)
    }

    @Test fun bridgeCallerIsScopedToMethod() {
        val pn = "com.pocketnotify.app"
        val qq = "com.tencent.mobileqq"
        for (caller in listOf(pn, qq, "other", "", null)) {
            assertEquals(caller == pn, allowedBridgeCaller("external_harvest", caller))
            for (method in listOf("enter", "done", "sync_harvest")) {
                assertEquals(caller == qq, allowedBridgeCaller(method, caller))
            }
            assertFalse(allowedBridgeCaller("unknown", caller))
        }
    }

    @Test fun hostFreezeFilesAndValues() {
        assertEquals(listOf("/sys/fs/cgroup/apps/uid_10387/cgroup.freeze",
            "/sys/fs/cgroup/uid_10387/cgroup.freeze"), HostFreezeGuard.cgroupFreezePaths(10387))
        assertTrue(HostFreezeGuard.isFrozenText("1"))
        assertTrue(HostFreezeGuard.isFrozenText(" 1\n"))
        for (text in listOf(null, "", "0\n", "10", "true")) assertFalse(HostFreezeGuard.isFrozenText(text))
    }

    @Test fun enterSessionRouting() {
        fun unexpected(): Long = error("unexpected freeform receipt")
        assertEquals(42L, enterSession(42L, 0, ::unexpected))
        assertEquals(0L, enterSession(0L, 0, ::unexpected))
        assertEquals(0L, enterSession(null, 2, ::unexpected))
        assertEquals(17L, enterSession(null, 0) { 17L })
        assertEquals(18L, enterSession(null, -1) { 18L })
    }

    @Test fun clickPriority() {
        for (enabled in listOf(true, false)) for (forced in listOf(true, false)) {
            assertFalse(FreeformRules.headless(enabled, forced, true))
            assertEquals(enabled || forced, FreeformRules.headless(enabled, forced, false))
        }
    }

    @Test fun standaloneAutoDoesNotAuthorizeWindowFallback() {
        assertFalse(FreeformRules.autoAllowed(false, false))
        assertTrue(FreeformRules.autoAllowed(false, true))
        assertTrue(FreeformRules.autoAllowed(true, false))
        assertTrue(FreeformRules.autoAllowed(true, true))
        assertFalse(FreeformRules.autoFallbackToWindow(false, "auto:local"))
        assertTrue(FreeformRules.autoFallbackToWindow(true, "auto:qq-farm"))
        assertFalse(FreeformRules.autoFallbackToWindow(true, "click"))
        assertFalse(FreeformRules.autoFallbackToWindow(true, null))
    }

    @Test fun islandReminderPriority() {
        val at = java.util.Calendar.getInstance().apply { set(2026, 5, 1, 19, 50) }.timeInMillis
        val cloud = formatHeadlessIsland("除草1", at, "农场", true, true, "", true)
        assertEquals("后台巡检完成", cloud.title)
        assertEquals("下次 19:50", cloud.pill)
        assertEquals("已预定云端提醒 19:50（农场）", cloud.subTitle)
        assertEquals("本轮：除草1", cloud.detail)
        val failed = formatHeadlessIsland("", at, "", true, false, "", true)
        assertEquals("云端失败", failed.pill)
        assertEquals("云端同步失败（未知错误）", failed.subTitle)
        assertEquals("本轮：已完成巡检，暂无待处理操作", failed.detail)
        assertEquals("已同步云端提醒：暂无计划", formatHeadlessIsland("", 0, "", true, true, "", false).subTitle)
        assertEquals("已预定本地提醒 19:50", formatHeadlessIsland("", at, "", false, false, "", true).subTitle)
        assertEquals("巡检完成", formatHeadlessIsland("", at, "", false, false, "", false).pill)
    }

    @Test fun islandProtocolAndTimeoutUnits() {
        assertEquals(3, setOf(
            HarvestNotifier.NOTIFY_ID_HEADLESS_PROGRESS,
            HarvestNotifier.NOTIFY_ID_HEADLESS_RESULT,
            HarvestNotifier.NOTIFY_ID_HEADLESS_ISLAND_RESULT
        ).size)
        for (mode in listOf("starting", "launching", "running", "done", "error")) {
            val result = mode == "done" || mode == "error"
            val payload = IslandPayload(mode, "状态", "内容\n\"详情\"")
            val expectedMs = if (result) 12_000L else 120_000L
            assertEquals(expectedMs, payload.timeoutMs)
            assertEquals(expectedMs, payload.islandTimeoutMs)
            val params = payload.focusParams()["param_v2"] as Map<*, *>
            assertEquals(1, params["protocol"])
            assertEquals(false, params["enableFloat"])
            assertEquals(false, params["islandFirstFloat"])
            assertEquals(if (result) 1L else 2L, params["timeout"])
            val base = params["baseInfo"] as Map<*, *>
            assertEquals(payload.detail, base["content"])
            assertFalse(base.containsKey("subTitle"))
            val island = params["param_island"] as Map<*, *>
            assertEquals(if (result) 12L else 120L, island["islandTimeout"])
            val big = island["bigIslandArea"] as Map<*, *>
            val right = big["imageTextInfoRight"] as Map<*, *>
            assertEquals(mapOf("title" to payload.pill), right["textInfo"])
        }
        val params = IslandPayload("done").focusParams(60001, 1001)["param_v2"] as Map<*, *>
        assertEquals(2L, params["timeout"])
        assertEquals(2L, (params["param_island"] as Map<*, *>)["islandTimeout"])
    }

    @Test fun reportBranches() {
        val result = formatHeadlessResult("除草1", 12345, "农场", true, true, "", true)
        assertEquals("QQ农牧场后台巡检完成", result.first)
        assertTrue(result.second.matches(Regex("本轮：除草1\n已预约下次云端提醒：..:..（农场）")))
        fun report(at: Long, cloud: Boolean, synced: Boolean, local: Boolean) =
            formatHeadlessResult("", at, "", cloud, synced, "超时", local).second
        assertEquals("本轮：已完成巡检，暂无待处理操作\n已同步云端提醒：暂无待成熟计划", report(0, true, true, false))
        assertTrue(report(1, true, false, true).contains("云端提醒同步失败（超时）；已预约本地提醒："))
        assertTrue(report(1, true, false, false).endsWith("云端提醒同步失败（超时）"))
        assertTrue(report(1, false, false, true).contains("已预约下次本地提醒："))
        assertTrue(report(0, false, false, false).endsWith("未开启下次收获提醒"))
    }

    @Test fun isolatedTasks() {
        val dump = """
            Display #0 (activities from top to bottom):
              * Task{abc #100}
              topResumedActivity=ActivityRecord{abc com.tencent.mobileqq/.minigame.GameActivity}
            Display #2 (activities from top to bottom):
              * Task{def #24 type=standard}
                * Task{def #24}
                * Task{abc #0}
                * Task{edf #31}
                mLastTask=Task{abc #100}
            Display #20 (activities from top to bottom):
              * Task{fff #44}
        """.trimIndent()
        assertTrue(DisplayTasks.onMain(dump))
        assertFalse(DisplayTasks.onMain(dump.replace("#0 (", "#1 (")))
        assertEquals(setOf(24, 31), DisplayTasks.ids(dump, 2))
        assertTrue(DisplayTasks.ids(dump, 0).isEmpty())
        assertTrue(DisplayTasks.ids(dump, 3).isEmpty())
    }

    @Test fun patrolLoopbackValidation() {
        val secret = PatrolLoopback.generateSecret()
        assertEquals(48, secret.length)
        assertTrue(PatrolLoopback.secretMatches(secret, secret))
        assertFalse(PatrolLoopback.secretMatches(secret, secret + "x"))
        assertFalse(PatrolLoopback.secretMatches("", ""))
        val now = 1_700_000_000_000L
        assertTrue(PatrolLoopback.isValidEndpoint(12345, secret, 22, 22, now - 5_000L, now))
        assertFalse(PatrolLoopback.isValidEndpoint(12345, secret, 22, 21, now - 5_000L, now))
        assertFalse(PatrolLoopback.isValidEndpoint(0, secret, 22, 22, now - 5_000L, now))
        assertFalse(PatrolLoopback.isValidEndpoint(12345, secret, 22, 22, now - 200_000L, now))
    }

    @Test fun patrolLoopbackHandlesLargeActivityReportPayload() {
        val secret = PatrolLoopback.generateSecret()
        val largeJson = buildString {
            append("[")
            var i = 1
            while (length < 16_384) {
                if (i > 1) append(",")
                append("""{"id":"$i","scene":1,"name":"活动测试名称_$i","bodyTag":103,"supported":true}""")
                i++
            }
            append("]")
        }
        assertTrue(largeJson.toByteArray(Charsets.UTF_8).size > 16_384)
        var receivedOp: String? = null
        var receivedJson: String? = null
        val server = PatrolLoopback.Server(secret) { req ->
            receivedOp = req.optString("op")
            receivedJson = req.optString("activities_json", "")
            org.json.JSONObject().put("ok", true)
        }
        try {
            val req = org.json.JSONObject()
                .put("op", "activity_report")
                .put("secret", secret)
                .put("activities_json", largeJson)
            val resp = PatrolLoopback.send(server.port, req)
            assertNotNull(resp)
            assertTrue(resp!!.optBoolean("ok"))
            assertEquals("activity_report", receivedOp)
            assertEquals(largeJson, receivedJson)
        } finally {
            server.close()
        }
    }
}
