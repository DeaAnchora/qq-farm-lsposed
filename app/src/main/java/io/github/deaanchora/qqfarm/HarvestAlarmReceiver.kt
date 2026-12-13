package io.github.deaanchora.qqfarm

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

class HarvestAlarmReceiver : BroadcastReceiver() {
    companion object {
        private const val GAME_SYNC_PREFS = "game_activation"
        private const val SEEN_GAME_SYNC = "seen_game_sync"

        internal fun hasGameSync(context: Context): Boolean =
            context.getSharedPreferences(GAME_SYNC_PREFS, Context.MODE_PRIVATE).getBoolean(SEEN_GAME_SYNC, false)
    }

    override fun onReceive(context: Context, intent: Intent) {
        try {
            when (intent.action) {
                FreeformRules.EXTERNAL -> {
                    if (Build.VERSION.SDK_INT >= 34 && sentFromPackage?.let { it != FreeformRules.PN } == true) return
                    Freeform.external(context, intent)
                }
                FreeformRules.ENTER, FreeformRules.DONE -> {
                    if (Build.VERSION.SDK_INT >= 34 && sentFromPackage != C.QQ_PKG) return
                    val session = Freeform.receipt(context, intent)
                    if (isOrderedBroadcast && session > 0) resultData = session.toString()
                }
                HarvestNotifier.ACTION_SYNC_HARVEST -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                        sentFromPackage != C.QQ_PKG
                    ) return
                    if (!intent.hasExtra(HarvestNotifier.EXTRA_ENABLED) ||
                        !intent.hasExtra(HarvestNotifier.EXTRA_HARVEST_AT)
                    ) return
                    HarvestNotifier.handleSync(
                        context,
                        ConfigStore.loadInApp(context).notifyOnHarvest && intent.getBooleanExtra(HarvestNotifier.EXTRA_ENABLED, false),
                        intent.getLongExtra(HarvestNotifier.EXTRA_HARVEST_AT, 0L),
                        intent.getStringExtra(HarvestNotifier.EXTRA_REASON).orEmpty().take(160),
                        intent.getLongExtra(HarvestNotifier.EXTRA_FARM_NEXT_AT, 0L),
                        intent.getLongExtra(HarvestNotifier.EXTRA_RANCH_NEXT_AT, 0L)
                    )
                    // Only this inbound path marks activation; local changes to reminders never do.
                    if (!hasGameSync(context)) {
                        context.getSharedPreferences(GAME_SYNC_PREFS, Context.MODE_PRIVATE).edit()
                            .putBoolean(SEEN_GAME_SYNC, true).apply()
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
