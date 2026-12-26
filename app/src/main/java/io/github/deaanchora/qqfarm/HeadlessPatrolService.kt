package io.github.deaanchora.qqfarm

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** All session transitions run on the module main thread. Pipe I/O runs on workers. */
class HeadlessPatrolService : Service() {
    companion object {
        const val ACTION_CANCEL = "io.github.deaanchora.qqfarm.CANCEL_PATROL"
        private const val FAILED = "后台巡检失败，请点击打开农场"
        private var active: HeadlessPatrolService? = null

        internal fun start(c: Context, url: String?, source: String): Boolean = try {
            // The proxy is exported. Only fixed farm routes can reach the privileged helper.
            val route = if (url == HarvestNotifier.FARM_FALLBACK_URI) url else HarvestNotifier.FARM_LAUNCH_URI
            c.startForegroundService(Intent(c, HeadlessPatrolService::class.java)
                .putExtra("url", route).putExtra("source", source.take(80))) != null
        } catch (_: IllegalStateException) {
            false
        } catch (_: SecurityException) {
            false
        }

        internal fun startFromBackground(c: Context, url: String?, source: String, allowRootExempt: Boolean): Boolean {
            if (start(c, url, source)) return true
            if (!allowRootExempt) return false
            runCatching {
                HyperOsWindowHelper.command("su", "-c",
                    "cmd deviceidle tempwhitelist -d 30000 ${C.MODULE_PKG}", timeoutMs = 2000)
            }
            val started = start(c, url, source)
            if (!started) Log.w(C.TAG, "Background patrol start failed after idle exemption retry")
            return started
        }

        internal fun receipt(i: Intent): Long? = active?.accept(i)
    }

    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("window_session", MODE_PRIVATE) }
    private var session = 0L
    private var display = -1
    private var task = -1
    @Volatile private var closing = false
    private val island by lazy { SuperIsland(applicationContext) }
    private var launchingSent = false
    private fun showLaunching() {
        if (launchingSent || task > 0) return
        launchingSent = true
        island.progress(IslandPayload("launching", "打开农场", "正在离屏打开 QQ 农场…"))
    }

    private var launched = false
    @Volatile private var child: Process? = null
    @Volatile private var closed = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var loopback: PatrolLoopback.Server? = null
    private var loopbackSecret: String = ""
    private val drained = java.util.concurrent.CountDownLatch(1)
    private val started = java.util.concurrent.CountDownLatch(1)

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_CANCEL) {
            if (session == 0L) stopSelf() else finishPatrol(null, cancel = true)
            return START_NOT_STICKY
        }
        if (closing || session != 0L) return START_NOT_STICKY
        try {
            val progress = HarvestNotifier.headlessProgress(this)
            val id = HarvestNotifier.NOTIFY_ID_HEADLESS_PROGRESS
            if (Build.VERSION.SDK_INT >= 29) startForeground(id, progress, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(id, progress)
        } catch (e: RuntimeException) {
            Log.w(C.TAG, "Patrol foreground: ${e.javaClass.simpleName}")
            if (session == 0L) {
                stopSelf()
                if (FreeformRules.autoFallbackToWindow(ConfigStore.loadInApp(this).freeformAutoLaunch,
                        intent.getStringExtra("source"))) {
                    Freeform.fallbackAuto(applicationContext, intent.getStringExtra("url"))
                } else HarvestNotifier.postHeadlessResultNotification(this, FAILED, failure = true)
            }
            return START_NOT_STICKY
        }
        Freeform.prepareLaunch(applicationContext)
        session = System.currentTimeMillis()
        active = this
        island.progress(IslandPayload("starting", "准备后台", "正在准备离屏环境…"))
        wakeLock = runCatching {
            getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "${C.MODULE_PKG}:headless_patrol")
                ?.apply { setReferenceCounted(false); acquire(120_000L) }
        }.getOrNull()
        loopbackSecret = PatrolLoopback.generateSecret()
        loopback = runCatching {
            PatrolLoopback.Server(loopbackSecret) { req -> handleLoopback(req) }
        }.getOrNull()
        prefs.edit().putLong("headless_session", session).putLong("headless_start", session)
            .putInt("headless_display_id", -1).putInt("headless_task_id", -1).apply()
        Log.i(C.TAG, "Patrol started: session=$session port=${loopback?.port ?: -1}")
        main.postDelayed({ if (display < 1) finishPatrol(FAILED) }, 20_000)
        main.postDelayed({ finishPatrol("后台巡检超时，已自动清理") }, 95_000)
        val url = intent.getStringExtra("url").orEmpty()
        thread(name = "farm-display") { runHelper(url) }
        return START_NOT_STICKY
    }

    private fun runHelper(url: String) {
        try {
            val cmd = "CLASSPATH=${WindowLauncher.quote(applicationInfo.sourceDir)} app_process /system/bin " +
                "${HeadlessDisplayHelper::class.java.name} 110 ${WindowLauncher.quote(url)} ${android.os.Process.myUid()}"
            val process = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            child = process
            started.countDown()
            if (closing) runCatching { process.outputStream.close() }
            process.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { raw ->
                    val line = raw.trim()
                    if (line == "VD_CLOSED") closed = true
                    main.post {
                        if (!closing) when {
                            line == "ALREADY_ON_MAIN" -> finishPatrol("QQ农场已在前台运行，无需后台巡检", failure = false)
                            line == "LAUNCH_FAILED" -> finishPatrol(FAILED)
                            line == "LAUNCHED" -> { launched = true; showLaunching() }
                            line.startsWith("VD_READY ") -> {
                                showLaunching()
                                display = line.substringAfter(' ').toIntOrNull() ?: -1
                                prefs.edit().putInt("headless_display_id", display).apply()
                                loopback?.let { srv ->
                                    if (display > 0 && loopbackSecret.isNotEmpty()) {
                                        runCatching { ConfigStore.savePatrolIpc(this, srv.port, loopbackSecret, display, session) }
                                    }
                                }
                                Log.i(C.TAG, "Patrol display ready: display=$display")
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(C.TAG, "Patrol helper: ${e.javaClass.simpleName}")
        } finally {
            started.countDown()
            drained.countDown()
            main.post { finishPatrol(FAILED) }
        }
    }

    private fun accept(i: Intent): Long? {
        val id = i.getIntExtra("task_id", -1)
        if (i.action == FreeformRules.ENTER) {
            val screen = i.getIntExtra("display_id", -1)
            Log.i(C.TAG, "Patrol ENTER recv: screen=$screen expected=$display task=$id curTask=$task launched=$launched closing=$closing")
            if (screen == 0) return null
            if (closing || display <= 0 || id <= 0 ||
                (screen != display && !(screen == -1 && launched))) return 0L
            if (task > 0 && task != id) return 0L
            if (task <= 0) island.progress(IslandPayload("running", "巡检中", "正在后台静默巡检农牧场…"))
            task = id
            prefs.edit().putInt("headless_task_id", id).apply()
            return session
        }
        Log.i(C.TAG, "Patrol DONE recv: reqSession=${i.getLongExtra("session", 0)} curSession=$session task=$id curTask=$task closing=$closing")
        if (i.getLongExtra("session", 0) != session) return null
        if (!closing && task > 0 && task == id) {
            // DONE can overtake the ordinary scheduling broadcast. Arm the same local plan first.
            val next = i.getLongExtra("next_harvest_at", 0)
            val reason = i.getStringExtra("next_reason").orEmpty().take(160)
            val local = i.getBooleanExtra("local_enabled", false) && ConfigStore.loadInApp(this).notifyOnHarvest
            val scheduled = local && runCatching {
                val saved = HarvestNotifier.readSnapshot(this)
                HarvestNotifier.handleSync(this, true, next, reason,
                    i.getLongExtra("farm_next_at", saved.farmNextAt), i.getLongExtra("ranch_next_at", saved.ranchNextAt))
                HarvestNotifier.readSnapshot(this).pendingHarvestAt == next && next > 0
            }.getOrDefault(false)
            val summary = i.getStringExtra("summary").orEmpty().take(512)
            val cloud = i.getBooleanExtra("cloud_enabled", false)
            val synced = i.getBooleanExtra("cloud_synced", false)
            val error = i.getStringExtra("cloud_error").orEmpty().take(120)
            val result = formatHeadlessResult(summary, next, reason, cloud, synced, error, scheduled)
            val payload = formatHeadlessIsland(summary, next, reason, cloud, synced, error, scheduled)
            finishPatrol(result.second, failure = false, title = result.first, payload = payload)
        }
        return 0L
    }

    private fun finishPatrol(message: String?, cancel: Boolean = false, failure: Boolean = true,
                             title: String = "QQ农牧场后台巡检", payload: IslandPayload? = null) {
        if (closing) return
        closing = true
        main.removeCallbacksAndMessages(null)
        thread(name = "farm-display-close") {
            val clean = runCatching {
                started.await(2, TimeUnit.SECONDS)
                val process = child ?: return@runCatching false
                runCatching {
                    process.outputStream.bufferedWriter().use { it.write(if (cancel) "CANCEL\n" else "EXIT $task\n") }
                }
                val deadline = android.os.SystemClock.elapsedRealtime() + 5000L
                if (!process.waitFor(5, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    false
                } else {
                    drained.await((deadline - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
                    closed && process.exitValue() == 0
                }
            }.getOrDefault(false)
            val warning = if (clean) "" else "\n未确认离屏资源已释放"
            val text = if (clean) message else message?.removeSuffix("，已自动清理")?.plus(warning)
            val finalPayload = when {
                cancel -> IslandPayload("cancel")
                payload != null -> payload.copy(detail = payload.detail + warning)
                failure -> IslandPayload("error", "巡检失败", text.orEmpty(), title)
                else -> IslandPayload("done", "巡检完成", text.orEmpty(), title)
            }
            val delivered = island.finish(finalPayload)
            main.post {
                if (active !== this) return@post
                try {
                    Log.i(C.TAG, "Patrol finished: cancelled=$cancel, closed=$clean, failure=$failure, island=$delivered")
                    if (!cancel && text != null) {
                        HarvestNotifier.postHeadlessResultNotification(this, text, title, failure, quiet = delivered)
                    }
                } finally {
                    clearSession()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    private fun handleLoopback(req: org.json.JSONObject): org.json.JSONObject {
        val op = req.optString("op")
        if (op == "activity_report") {
            ActivityMonitor.handleReport(applicationContext, req.optString("activities_json", ""))
            return org.json.JSONObject().put("ok", true)
        }
        val intent = when (op) {
            "enter" -> Intent(FreeformRules.ENTER)
                .putExtra("task_id", req.optInt("task_id", -1))
                .putExtra("display_id", req.optInt("display_id", -1))
            "done" -> Intent(FreeformRules.DONE)
                .putExtra("task_id", req.optInt("task_id", -1))
                .putExtra("session", req.optLong("session", 0L))
                .putExtra("headless", req.optBoolean("headless", true))
                .putExtra("summary", req.optString("summary", ""))
                .putExtra("next_harvest_at", req.optLong("next_harvest_at", 0L))
                .putExtra("farm_next_at", req.optLong("farm_next_at", 0L))
                .putExtra("ranch_next_at", req.optLong("ranch_next_at", 0L))
                .putExtra("next_reason", req.optString("next_reason", ""))
                .putExtra("local_enabled", req.optBoolean("local_enabled", false))
                .putExtra("cloud_enabled", req.optBoolean("cloud_enabled", false))
                .putExtra("cloud_synced", req.optBoolean("cloud_synced", false))
                .putExtra("cloud_error", req.optString("cloud_error", ""))
            else -> return org.json.JSONObject().put("ok", false)
        }
        var reply: Long? = null
        val latch = java.util.concurrent.CountDownLatch(1)
        main.post {
            try {
                reply = accept(intent)
            } finally {
                latch.countDown()
            }
        }
        latch.await(3, TimeUnit.SECONDS)
        val token = reply ?: 0L
        return org.json.JSONObject()
            .put("ok", reply != null)
            .put("session", token)
            .put("headless", token > 0L)
    }

    private fun clearSession() {
        active = null
        runCatching { loopback?.close() }
        loopback = null
        loopbackSecret = ""
        runCatching { ConfigStore.clearPatrolIpc(this) }
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
        prefs.edit().remove("headless_session").remove("headless_start")
            .remove("headless_display_id").remove("headless_task_id").apply()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        finishPatrol(FAILED)
    }

    override fun onDestroy() {
        if (active === this) {
            finishPatrol(null, cancel = true)
            clearSession()
        }
        super.onDestroy()
    }
}
