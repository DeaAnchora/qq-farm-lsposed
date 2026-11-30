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
    private const val SYNC_TOLERANCE_MS = 10_000L
    private const val RESYNC_INTERVAL_MS = 10 * 60 * 1000L
    private data class Update(val enabled: Boolean, val harvestAt: Long, val reason: String)

    private var lastSent: Update? = null
    private var lastSentAtMs = 0L
    private var failureLogged = false

    @Synchronized
    fun sync(context: Context?, enabled: Boolean, harvestAt: Long, reason: String, farmNextAt: Long, ranchNextAt: Long) {
        if (context == null) return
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
