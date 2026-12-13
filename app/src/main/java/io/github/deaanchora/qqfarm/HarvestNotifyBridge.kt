package io.github.deaanchora.qqfarm

import android.app.BroadcastOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/** Sends harvest targets from the hooked QQ process without scheduling anything there. */
object HarvestNotifyBridge {
    private val handler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    @Volatile private var session = 0L
    private var task = -1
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
            if (!activity.hasWindowFocus()) {
                if (attempt < 100) handler.postDelayed({ confirm(attempt + 1) }, 500)
                return
            }
            val id = activity.taskId
            val result = object : android.content.BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    val token = resultData?.toLongOrNull() ?: return
                    if (!GameHooks.farmActive || !FreeformRules.live(System.currentTimeMillis(), token, 180_000)) return
                    synchronized(this@HarvestNotifyBridge) {
                        session = token
                        task = id
                        sawBusy = BridgeState.busy
                        freshSummary = ""
                    }
                    handler.postDelayed({ trigger(token) }, 2500)
                }
            }
            runCatching {
                val app = activity.applicationContext
                val intent = event(FreeformRules.ENTER, id)
                if (Build.VERSION.SDK_INT >= 34) app.sendOrderedBroadcast(intent, null, identity(), result, handler, 0, null, null)
                else app.sendOrderedBroadcast(intent, null, result, handler, 0, null, null)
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
        session = 0
        previousSummary = ""
        freshSummary = ""
        sawBusy = false
    }

    @Synchronized fun summary(text: String) {
        if (session > 0) freshSummary = text
    }

    @Synchronized fun progress(context: Context?, busy: Boolean, known: Boolean, text: String, next: Long) {
        val changed = text.isNotBlank() && text != previousSummary
        if (text.isNotBlank()) previousSummary = text
        val token = session
        if (context == null || !GameHooks.farmActive || !FreeformRules.live(System.currentTimeMillis(), token, 180_000)) return
        if (busy) sawBusy = true
        if (busy || !known || !(sawBusy || changed || freshSummary.isNotBlank())) return
        session = 0
        val done = event(FreeformRules.DONE, task).putExtra("session", token)
            .putExtra("summary", text.ifBlank { freshSummary }.take(512)).putExtra("next_harvest_at", next)
        runCatching { context.sendBroadcast(done, null, identity()) }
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

        try {
            val intent = Intent(HarvestNotifier.ACTION_SYNC_HARVEST)
                .setComponent(ComponentName(C.MODULE_PKG, "${C.MODULE_PKG}.HarvestAlarmReceiver"))
                .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                .putExtra(HarvestNotifier.EXTRA_ENABLED, update.enabled)
                .putExtra(HarvestNotifier.EXTRA_HARVEST_AT, update.harvestAt)
                .putExtra(HarvestNotifier.EXTRA_REASON, update.reason)
                .putExtra(HarvestNotifier.EXTRA_FARM_NEXT_AT, farmNextAt)
                .putExtra(HarvestNotifier.EXTRA_RANCH_NEXT_AT, ranchNextAt)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
                context.sendBroadcast(intent, null, options)
            } else {
                context.sendBroadcast(intent)
            }
            lastSent = update
            lastSentAtMs = now
            failureLogged = false
            if (!samePlan && update.enabled && update.harvestAt > 0L) {
                val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(update.harvestAt))
                val detail = update.reason.ifBlank { "农牧场成熟" }
                LogBus.add("info", "已预约收获提醒通知：$time（$detail）")
            }
        } catch (e: Throwable) {
            if (!failureLogged) {
                failureLogged = true
                LogBus.add("warn", "无法发送收获提醒计划：${e.javaClass.simpleName}")
            }
        }
    }
}
