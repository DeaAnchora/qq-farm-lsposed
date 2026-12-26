package io.github.deaanchora.qqfarm

import android.app.BroadcastOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import de.robv.android.xposed.XposedBridge
import java.util.concurrent.Executors
import android.os.SystemClock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/** Sends harvest targets from the hooked QQ process without scheduling anything there. */
object HarvestNotifyBridge {
    private val handler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private val ipc = Executors.newSingleThreadExecutor { job ->
        Thread(job, "FarmBridge").apply { isDaemon = true }
    }

    // Only called on the IPC worker. Reuse the exact broadcast payload for both transports.
    private fun call(app: Context, method: String, intent: Intent): Bundle? = try {
        app.contentResolver.call(BridgeProvider.URI, method, null, intent.extras)
            ?.takeIf { it.getBoolean("handled") }
    } catch (e: Exception) {
        XposedBridge.log("[${C.TAG}] $method provider failed: $e")
        null
    }

    @Volatile private var session = 0L
    private var task = -1
    private var headless = false
    @Volatile private var loopbackEndpoint: Pair<Int, String>? = null
    private var sawBusy = false
    private var freshSummary = ""
    private var previousSummary = ""

    private fun event(action: String, id: Int) = Intent(action)
        .setComponent(ComponentName(C.MODULE_PKG, "${C.MODULE_PKG}.HarvestAlarmReceiver"))
        .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES or Intent.FLAG_RECEIVER_FOREGROUND)
        .putExtra("task_id", id)

    private fun identity() = if (Build.VERSION.SDK_INT >= 34)
        BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle() else null

    fun entered(activity: android.app.Activity) {
        // A preloaded runtime behind AppLock must not acknowledge entry.
        fun confirm(attempt: Int) {
            if (activity.isDestroyed || activity.isFinishing || !GameHooks.farmActive) return
            val display = GameHooks.displayId(activity) ?: -1
            val visible = display > 0 && activity.window?.decorView?.windowVisibility == android.view.View.VISIBLE
            if (!activity.hasWindowFocus() && !visible) {
                if (attempt < 100) handler.postDelayed({ confirm(attempt + 1) }, 500)
                return
            }
            val id = activity.taskId
            if (session > 0L && task == id && FreeformRules.live(System.currentTimeMillis(), session, 180_000)) return
            val app = activity.applicationContext
            val intent = event(FreeformRules.ENTER, id).putExtra("display_id", display)
            fun accept(token: Long?, background: Boolean, via: String) {
                XposedBridge.log("[${C.TAG}] ENTER reply: via=$via token=$token headless=$background display=$display task=$id")
                if (token == null || !GameHooks.farmActive || !FreeformRules.live(System.currentTimeMillis(), token, 180_000)) return
                // An asynchronous patrol reply must not re-mute a reused foreground runtime.
                if (activity.isDestroyed || activity.isFinishing || !GameHooks.isCurrentActivity(activity)) return
                if (background && (display <= 0 || GameHooks.displayId(activity) != display)) return
                HeadlessAudioMute.setHeadlessSession(background)
                val alreadyActive = synchronized(this@HarvestNotifyBridge) {
                    val same = session == token && task == id
                    headless = background
                    session = token
                    task = id
                    if (!same) {
                        sawBusy = BridgeState.busy
                        freshSummary = ""
                    }
                    same
                }
                if (!alreadyActive) handler.postDelayed({ trigger(token) }, 2500)
            }
            XposedBridge.log("[${C.TAG}] ENTER send: display=$display task=$id focus=${activity.hasWindowFocus()} visible=$visible")
            ipc.execute {
                val reply = call(app, "enter", intent)
                if (reply != null) {
                    handler.post { accept(reply.getLong("session"), reply.getBoolean("headless"), "provider") }
                    return@execute
                }
                if (display > 0) {
                    val ipcInfo = ConfigStore.readPatrolIpc()
                    if (ipcInfo != null && PatrolLoopback.isValidEndpoint(
                            ipcInfo.port, ipcInfo.secret, ipcInfo.display, display, ipcInfo.session, System.currentTimeMillis()
                        )
                    ) {
                        val req = org.json.JSONObject()
                            .put("op", "enter")
                            .put("secret", ipcInfo.secret)
                            .put("task_id", id)
                            .put("display_id", display)
                        val resp = PatrolLoopback.send(ipcInfo.port, req)
                        if (resp != null && resp.optBoolean("ok")) {
                            loopbackEndpoint = ipcInfo.port to ipcInfo.secret
                            val tok = resp.optLong("session", 0L)
                            val bg = resp.optBoolean("headless", tok > 0L)
                            handler.post { accept(tok, bg, "loopback") }
                            return@execute
                        }
                    }
                }
                val result = object : android.content.BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        accept(resultData?.toLongOrNull(), getResultExtras(false)?.getBoolean("headless") == true, "broadcast")
                    }
                }
                runCatching {
                    if (Build.VERSION.SDK_INT >= 34) app.sendOrderedBroadcast(intent, null, identity(), result, handler, 0, null, null)
                    else app.sendOrderedBroadcast(intent, null, result, handler, 0, null, null)
                }.onFailure { XposedBridge.log("[${C.TAG}] ENTER send failed: $it") }
            }
        }
        handler.post { confirm(0) }
    }

    private fun trigger(token: Long) {
        if (session != token || !GameHooks.farmActive || !FreeformRules.live(System.currentTimeMillis(), token, 120_000)) return
        if (ScriptBridge.isInjected() && !BridgeState.busy && !BridgeState.tripped) ScriptBridge.requestRunOnce("alarm")
        if (session == token) handler.postDelayed({ trigger(token) }, 5000)
    }

    @Synchronized fun resetCycle() {
        HeadlessAudioMute.setHeadlessSession(false)
        session = 0
        headless = false
        loopbackEndpoint = null
        previousSummary = ""
        freshSummary = ""
        sawBusy = false
    }

    @Synchronized fun summary(text: String) {
        if (session > 0) freshSummary = text
    }

    internal fun sendActivityReportLoopback(json: String): Boolean {
        fun trySend(port: Int, secret: String): Boolean {
            val req = org.json.JSONObject()
                .put("op", "activity_report")
                .put("secret", secret)
                .put("activities_json", json)
            val resp = PatrolLoopback.send(port, req)
            return resp?.optBoolean("ok") == true
        }
        val cached = loopbackEndpoint
        if (cached != null && trySend(cached.first, cached.second)) return true
        val ipcInfo = ConfigStore.readPatrolIpc() ?: return false
        if (!FreeformRules.live(System.currentTimeMillis(), ipcInfo.session, 180_000L)) return false
        if (cached != null && cached.first == ipcInfo.port && cached.second == ipcInfo.secret) return false
        return trySend(ipcInfo.port, ipcInfo.secret)
    }

    /** Claim completion before enqueuing the POST so even an immediate callback belongs to this cycle. */
    @Synchronized fun progress(context: Context?, busy: Boolean, known: Boolean, text: String, next: Long,
                               reason: String, cfg: FarmConfig): ((Boolean, String) -> Unit)? {
        val changed = text.isNotBlank() && text != previousSummary
        if (text.isNotBlank()) previousSummary = text
        val token = session
        if (context == null || !GameHooks.farmActive || !FreeformRules.live(System.currentTimeMillis(), token, 180_000)) return null
        if (busy) sawBusy = true
        if (busy || !known || !(sawBusy || changed || freshSummary.isNotBlank())) return null
        session = 0
        val done = event(FreeformRules.DONE, task).putExtra("session", token).putExtra("headless", headless)
            .putExtra("summary", freshSummary.ifBlank { text }.take(512)).putExtra("next_harvest_at", next)
            .putExtra("farm_next_at", BridgeState.farmNextAt).putExtra("ranch_next_at", BridgeState.ranchNextAt)
            .putExtra("next_reason", reason.take(160)).putExtra("local_enabled", cfg.notifyOnHarvest)
            .putExtra("cloud_enabled", cfg.cloudNotifyEnabled)
        val sent = java.util.concurrent.atomic.AtomicBoolean()
        fun complete(success: Boolean, error: String) {
            if (!sent.compareAndSet(false, true)) return
            done.putExtra("cloud_synced", success).putExtra("cloud_error", error.take(120))
            XposedBridge.log("[${C.TAG}] DONE send: session=$token task=$task headless=$headless cloudSynced=$success err=$error")
            val app = context.applicationContext
            val ep = loopbackEndpoint
            loopbackEndpoint = null
            ipc.execute {
                if (ep != null) {
                    val payload = org.json.JSONObject()
                        .put("op", "done")
                        .put("secret", ep.second)
                        .put("task_id", done.getIntExtra("task_id", -1))
                        .put("session", done.getLongExtra("session", 0L))
                        .put("headless", done.getBooleanExtra("headless", true))
                        .put("summary", done.getStringExtra("summary").orEmpty())
                        .put("next_harvest_at", done.getLongExtra("next_harvest_at", 0L))
                        .put("farm_next_at", done.getLongExtra("farm_next_at", 0L))
                        .put("ranch_next_at", done.getLongExtra("ranch_next_at", 0L))
                        .put("next_reason", done.getStringExtra("next_reason").orEmpty())
                        .put("local_enabled", done.getBooleanExtra("local_enabled", false))
                        .put("cloud_enabled", done.getBooleanExtra("cloud_enabled", false))
                        .put("cloud_synced", done.getBooleanExtra("cloud_synced", false))
                        .put("cloud_error", done.getStringExtra("cloud_error").orEmpty())
                    val resp = PatrolLoopback.send(ep.first, payload)
                    if (resp != null && resp.optBoolean("ok")) {
                        XposedBridge.log("[${C.TAG}] DONE reply: via=loopback ok=true")
                        return@execute
                    }
                }
                if (call(app, "done", done) == null) {
                    runCatching { app.sendBroadcast(done, null, identity()) }
                        .onFailure { XposedBridge.log("[${C.TAG}] DONE send failed: $it") }
                }
            }
        }
        if (!cfg.cloudNotifyEnabled) {
            complete(false, "")
            return null
        }
        val timeout = Runnable { complete(false, "云端同步超时") }
        handler.postDelayed(timeout, 8000)
        return { success, error ->
            handler.removeCallbacks(timeout)
            complete(success, error)
        }
    }

    private const val SYNC_TOLERANCE_MS = 10_000L
    private const val RESYNC_INTERVAL_MS = 10 * 60 * 1000L
    private data class Update(val enabled: Boolean, val harvestAt: Long, val reason: String)

    private var lastSent: Update? = null
    private var lastSentAtMs = 0L
    private var failureLogged = false

    @Synchronized
    fun hasEnabledPlan(): Boolean = lastSent?.enabled == true

    @Synchronized
    fun sync(context: Context?, enabled: Boolean, harvestAt: Long, reason: String, farmNextAt: Long, ranchNextAt: Long) {
        if (context == null || (!enabled && lastSent?.enabled != true)) return
        val update = if (enabled) Update(true, harvestAt, reason) else Update(false, 0L, "")
        val previous = lastSent
        val samePlan = previous != null && previous.enabled == update.enabled && previous.reason == update.reason &&
            (previous.harvestAt > 0L) == (update.harvestAt > 0L) &&
            abs(previous.harvestAt - update.harvestAt) <= SYNC_TOLERANCE_MS
        val now = SystemClock.elapsedRealtime()
        if (samePlan && now - lastSentAtMs < RESYNC_INTERVAL_MS) return

        val app = context.applicationContext
        val intent = Intent(HarvestNotifier.ACTION_SYNC_HARVEST)
            .setComponent(ComponentName(C.MODULE_PKG, "${C.MODULE_PKG}.HarvestAlarmReceiver"))
            .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            .putExtra(HarvestNotifier.EXTRA_ENABLED, update.enabled)
            .putExtra(HarvestNotifier.EXTRA_HARVEST_AT, update.harvestAt)
            .putExtra(HarvestNotifier.EXTRA_REASON, update.reason)
            .putExtra(HarvestNotifier.EXTRA_FARM_NEXT_AT, farmNextAt)
            .putExtra(HarvestNotifier.EXTRA_RANCH_NEXT_AT, ranchNextAt)
        lastSent = update
        lastSentAtMs = now
        ipc.execute {
            try {
                if (call(app, "sync_harvest", intent) == null) {
                    if (Build.VERSION.SDK_INT >= 34) app.sendBroadcast(intent, null, identity())
                    else app.sendBroadcast(intent)
                }
                synchronized(this@HarvestNotifyBridge) { failureLogged = false }
                if (!samePlan && update.enabled && update.harvestAt > 0L) {
                    val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(update.harvestAt))
                    val detail = update.reason.ifBlank { "农牧场成熟" }
                    LogBus.add("info", "已预约收获提醒通知：$time（$detail）")
                }
            } catch (e: Exception) {
                synchronized(this@HarvestNotifyBridge) {
                    if (lastSent === update) lastSentAtMs = -RESYNC_INTERVAL_MS
                    if (!failureLogged) {
                        failureLogged = true
                        LogBus.add("warn", "无法发送收获提醒计划：${e.javaClass.simpleName}")
                    }
                }
            }
        }
    }
}
