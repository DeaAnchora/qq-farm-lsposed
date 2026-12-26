package io.github.deaanchora.qqfarm

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import java.util.concurrent.Executors

class HarvestAlarmReceiver : BroadcastReceiver() {
    companion object {
        private const val GAME_SYNC_PREFS = "game_activation"
        private const val SEEN_GAME_SYNC = "seen_game_sync"
        private val activityReportExecutor by lazy {
            Executors.newSingleThreadExecutor { job ->
                Thread(job, "ActivityReport").apply { isDaemon = true }
            }
        }

        internal fun markGameSync(context: Context) {
            if (!hasGameSync(context)) {
                context.getSharedPreferences(GAME_SYNC_PREFS, Context.MODE_PRIVATE).edit()
                    .putBoolean(SEEN_GAME_SYNC, true).apply()
            }
        }

        internal fun syncFromGame(context: Context, extras: android.os.Bundle): Boolean {
            if (!extras.containsKey(HarvestNotifier.EXTRA_ENABLED) ||
                !extras.containsKey(HarvestNotifier.EXTRA_HARVEST_AT)) return false
            HarvestNotifier.handleSync(
                context,
                ConfigStore.loadInApp(context).notifyOnHarvest && extras.getBoolean(HarvestNotifier.EXTRA_ENABLED),
                extras.getLong(HarvestNotifier.EXTRA_HARVEST_AT),
                extras.getString(HarvestNotifier.EXTRA_REASON).orEmpty().take(160),
                extras.getLong(HarvestNotifier.EXTRA_FARM_NEXT_AT),
                extras.getLong(HarvestNotifier.EXTRA_RANCH_NEXT_AT)
            )
            markGameSync(context)
            return true
        }

        internal fun hasGameSync(context: Context): Boolean =
            context.getSharedPreferences(GAME_SYNC_PREFS, Context.MODE_PRIVATE).getBoolean(SEEN_GAME_SYNC, false)
    }

    override fun onReceive(context: Context, intent: Intent) {
        try {
            when (intent.action) {
                FreeformRules.EXTERNAL -> {
                    if (Build.VERSION.SDK_INT >= 34 && sentFromPackage?.let { it != FreeformRules.PN } == true) return
                    val pending = goAsync()
                    val finish = Freeform.once { pending.finish() }
                    var delegated = false
                    try {
                        Freeform.external(context, intent, finish)
                        delegated = true
                    } finally {
                        if (!delegated) finish()
                    }
                }
                FreeformRules.ENTER, FreeformRules.DONE -> {
                    if (Build.VERSION.SDK_INT >= 34 && sentFromPackage != C.QQ_PKG) return
                    val patrol = HeadlessPatrolService.receipt(intent)
                    if (patrol != null) {
                        if (isOrderedBroadcast && patrol > 0) {
                            resultData = patrol.toString()
                            setResultExtras(android.os.Bundle().apply { putBoolean("headless", true) })
                        }
                        return
                    }
                    if (intent.getIntExtra("display_id", 0) > 0) return
                    val session = Freeform.receipt(context, intent)
                    if (isOrderedBroadcast && session > 0) resultData = session.toString()
                }
                HarvestNotifier.ACTION_SYNC_HARVEST -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                        sentFromPackage != C.QQ_PKG
                    ) return
                    syncFromGame(context, intent.extras ?: return)
                }
                ActivityMonitor.ACTION_REPORT_ACTIVITIES -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                        !allowedBridgeCaller("activity_report", sentFromPackage)
                    ) return
                    val json = intent.getStringExtra(ActivityMonitor.EXTRA_ACTIVITIES_JSON)
                    if (!ActivityMonitor.isValidReportPayload(json)) return
                    val appCtx = context.applicationContext ?: context
                    val pending = goAsync()
                    val finish = Freeform.once { pending.finish() }
                    var delegated = false
                    try {
                        activityReportExecutor.execute {
                            try {
                                ActivityMonitor.handleReport(appCtx, json!!)
                            } catch (e: RuntimeException) {
                                Log.w(C.TAG, "Activity report broadcast failed", e)
                            } finally {
                                finish()
                            }
                        }
                        delegated = true
                    } finally {
                        if (!delegated) finish()
                    }
                }
                HarvestNotifier.ACTION_FIRE_HARVEST -> {
                    if (!HarvestNotifier.isOwnAlarm(context, intent.getStringExtra(HarvestNotifier.EXTRA_ALARM_TOKEN))) return
                    HarvestNotifier.handleAlarmFire(context, intent.getLongExtra(HarvestNotifier.EXTRA_HARVEST_AT, 0L))
                }
                Intent.ACTION_BOOT_COMPLETED,
                Intent.ACTION_MY_PACKAGE_REPLACED,
                AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED -> {
                    HarvestNotifier.rearmIfPending(context)
                    Freeform.restore(context.applicationContext)
                }
            }
        } catch (e: RuntimeException) {
            Log.w(C.TAG, "Unable to handle harvest reminder: ${intent.action}", e)
        }
    }
}
