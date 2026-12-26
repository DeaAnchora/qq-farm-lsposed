package io.github.deaanchora.qqfarm

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import java.util.UUID
import kotlin.math.abs

/** Owns the persisted harvest reminder and its single alarm in the module app. */
object HarvestNotifier {
    const val CHANNEL_ID = "qqfarm_harvest_ready"
    const val NOTIFY_ID_HARVEST = 1001
    const val NOTIFY_ID_TEST = 1002
    const val STATE_PREFS = "qqfarm_notify_state"
    const val ACTION_SYNC_HARVEST = "io.github.deaanchora.qqfarm.ACTION_SYNC_HARVEST"
    const val ACTION_FIRE_HARVEST = "io.github.deaanchora.qqfarm.ACTION_FIRE_HARVEST"
    const val FARM_LAUNCH_URI = "mqqapi://microapp/open?url=https%3A%2F%2Fm.q.qq.com%2Fa%2Fp%2F1112386029&src_type=web"
    const val FARM_FALLBACK_URI = "mqqapi://miniapp/open?_atype=1&_mappid=1112386029&_miniapptype=1&_mvid=&_vt=3"
    const val NOTIFY_LEAD_BUFFER_MS = 5_000L

    internal const val EXTRA_ENABLED = "enabled"
    internal const val EXTRA_HARVEST_AT = "harvest_at"
    internal const val EXTRA_REASON = "reason"
    internal const val EXTRA_FARM_NEXT_AT = "farm_next_at"
    internal const val EXTRA_RANCH_NEXT_AT = "ranch_next_at"
    internal const val EXTRA_ALARM_TOKEN = "alarm_token"
    private const val KEY_UPDATED_AT = "updated_at"
    private const val KEY_LAST_NOTIFIED_AT = "last_notified_at"
    private const val TARGET_TOLERANCE_MS = 15_000L
    private const val DAY_MS = 86_400_000L
    private const val ALARM_REQUEST_CODE = 1

    data class NotifySnapshot(
        val enabled: Boolean,
        val harvestAt: Long,
        val reason: String,
        val farmNextAt: Long,
        val ranchNextAt: Long,
        val updatedAt: Long,
        val lastNotifiedAt: Long
    ) {
        val pendingHarvestAt: Long
            get() = if (enabled && !sameTarget(harvestAt, lastNotifiedAt)) harvestAt else 0L
    }

    fun buildFarmLaunchIntent(context: Context): Intent {
        val pm = context.packageManager
        for (uri in listOf(FARM_LAUNCH_URI, FARM_FALLBACK_URI)) {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri))
                .setPackage(C.QQ_PKG)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (pm.resolveActivity(intent, 0) != null) return intent
        }
        return pm.getLaunchIntentForPackage(C.QQ_PKG)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?: Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "农牧场收获提醒", NotificationManager.IMPORTANCE_HIGH)
            channel.description = "作物成熟或牧场产出可收获时提醒"
            channel.enableVibration(true)
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    fun hasNotificationPermission(context: Context, channel: String = CHANNEL_ID): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        val manager = context.getSystemService(NotificationManager::class.java)
        return manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(channel)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun canScheduleExactAlarm(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    private fun prefs(context: Context) = context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)

    fun readSnapshot(context: Context): NotifySnapshot = with(prefs(context)) {
        NotifySnapshot(
            getBoolean(EXTRA_ENABLED, true), getLong(EXTRA_HARVEST_AT, 0L),
            getString(EXTRA_REASON, "").orEmpty(), getLong(EXTRA_FARM_NEXT_AT, 0L),
            getLong(EXTRA_RANCH_NEXT_AT, 0L), getLong(KEY_UPDATED_AT, 0L),
            getLong(KEY_LAST_NOTIFIED_AT, 0L)
        )
    }

    private fun sameTarget(first: Long, second: Long): Boolean =
        first > 0L && second > 0L && abs(first - second) <= TARGET_TOLERANCE_MS

    fun handleSync(
        context: Context, enabled: Boolean, harvestAt: Long, reason: String,
        farmNextAt: Long, ranchNextAt: Long
    ) {
        val now = System.currentTimeMillis()
        if (harvestAt < 0L || harvestAt > now + 30 * DAY_MS) return
        val previous = readSnapshot(context)
        val pending = enabled && harvestAt > 0L && now - harvestAt <= DAY_MS
        val alreadyNotified = pending && sameTarget(harvestAt, previous.lastNotifiedAt)
        prefs(context).edit()
            .putBoolean(EXTRA_ENABLED, enabled)
            .putLong(EXTRA_HARVEST_AT, if (pending) harvestAt else 0L)
            .putString(EXTRA_REASON, if (pending) reason else "")
            .putLong(EXTRA_FARM_NEXT_AT, if (pending) farmNextAt else 0L)
            .putLong(EXTRA_RANCH_NEXT_AT, if (pending) ranchNextAt else 0L)
            .putLong(KEY_UPDATED_AT, now)
            .apply()

        val manager = context.getSystemService(NotificationManager::class.java)
        if (!pending) {
            cancelAlarm(context)
            manager.cancel(NOTIFY_ID_HARVEST)
            return
        }
        val oldTarget = previous.harvestAt.takeIf { it > 0L } ?: previous.lastNotifiedAt
        if (harvestAt > now && !sameTarget(harvestAt, oldTarget)) manager.cancel(NOTIFY_ID_HARVEST)
        if (alreadyNotified) cancelAlarm(context) else armAlarm(context, harvestAt)
    }

    fun handleAlarmFire(context: Context, expectedHarvestAt: Long) {
        val snap = readSnapshot(context)
        if (!snap.enabled || snap.harvestAt <= 0L) return
        if (expectedHarvestAt > 0L && !sameTarget(snap.harvestAt, expectedHarvestAt)) return
        if (sameTarget(snap.harvestAt, snap.lastNotifiedAt)) return
        restorePending(context, snap)
    }

    fun rearmIfPending(context: Context) {
        restorePending(context, readSnapshot(context))
    }

    private fun restorePending(context: Context, snap: NotifySnapshot) {
        if (snap.pendingHarvestAt <= 0L) return
        val now = System.currentTimeMillis()
        when {
            now < snap.harvestAt -> armAlarm(context, snap.harvestAt)
            now - snap.harvestAt <= DAY_MS -> deliverHarvest(context, snap)
            else -> {
                cancelAlarm(context)
                prefs(context).edit().putLong(EXTRA_HARVEST_AT, 0L).apply()
            }
        }
    }

    private fun deliverHarvest(context: Context, snap: NotifySnapshot) {
        val posted = postHarvestNotification(context, snap.reason, snap.harvestAt, isTest = false)
        prefs(context).edit().apply {
            if (posted) putLong(KEY_LAST_NOTIFIED_AT, snap.harvestAt)
            putLong(EXTRA_HARVEST_AT, 0L)
        }.apply()
        cancelAlarm(context)
        Freeform.auto(context, "local:${snap.harvestAt}", null)
    }

    private fun alarmIntent(context: Context) = Intent(ACTION_FIRE_HARVEST)
        .setComponent(ComponentName(context, HarvestAlarmReceiver::class.java))

    // The receiver is exported for QQ sync; only our immutable alarm carries this token.
    internal fun isOwnAlarm(context: Context, token: String?): Boolean =
        token != null && token == prefs(context).getString(EXTRA_ALARM_TOKEN, null)

    private fun armAlarm(context: Context, harvestAt: Long) {
        val state = prefs(context)
        val token = state.getString(EXTRA_ALARM_TOKEN, null) ?: UUID.randomUUID().toString().also {
            state.edit().putString(EXTRA_ALARM_TOKEN, it).apply()
        }
        val intent = alarmIntent(context).putExtra(EXTRA_HARVEST_AT, harvestAt).putExtra(EXTRA_ALARM_TOKEN, token)
        val alarm = PendingIntent.getBroadcast(
            context, ALARM_REQUEST_CODE, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val manager = context.getSystemService(AlarmManager::class.java)
        val triggerAt = maxOf(harvestAt + NOTIFY_LEAD_BUFFER_MS, System.currentTimeMillis() + 1_000L)
        if (canScheduleExactAlarm(context)) {
            try {
                manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, alarm)
                return
            } catch (_: SecurityException) {
                // Exact alarm access can be revoked between the check and the call.
            }
        }
        manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, alarm)
    }

    private fun cancelAlarm(context: Context) {
        val alarm = PendingIntent.getBroadcast(
            context, ALARM_REQUEST_CODE, alarmIntent(context), PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        ) ?: return
        context.getSystemService(AlarmManager::class.java).cancel(alarm)
        alarm.cancel()
    }

    fun postHarvestNotification(context: Context, reason: String, harvestAt: Long, isTest: Boolean): Boolean {
        return try {
            if (!hasNotificationPermission(context)) return false
            ensureChannel(context)
            val id = if (isTest) NOTIFY_ID_TEST else NOTIFY_ID_HARVEST
            val tap = PendingIntent.getActivity(
                context, id, FarmLaunchProxyActivity.intent(context, "local_click"), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val text = "${reason.ifBlank { "作物或牧场产出已就绪" }}，点击直接进入《QQ经典农场》"
            val notification = Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_harvest_notification)
                .setContentTitle(if (isTest) "QQ农牧场测试通知" else "QQ农牧场可收获啦")
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setWhen(harvestAt)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_REMINDER)
                .setContentIntent(tap)
                .build()
            context.getSystemService(NotificationManager::class.java).notify(id, notification)
            true
        } catch (e: RuntimeException) {
            Log.w(C.TAG, "Unable to post harvest notification", e)
            false
        }
    }

    const val ACTIVITY_CHANNEL_ID = "qqfarm_new_activity"
    const val NOTIFY_ID_ACTIVITY = 1003

    fun postNewActivityNotification(context: Context, title: String, body: String): Boolean {
        return try {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(ACTIVITY_CHANNEL_ID, "农牧场新活动提醒",
                NotificationManager.IMPORTANCE_HIGH))
            if (!hasNotificationPermission(context, ACTIVITY_CHANNEL_ID)) return false
            val tap = PendingIntent.getActivity(context, NOTIFY_ID_ACTIVITY, Intent(context, AboutActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val notification = Notification.Builder(context, ACTIVITY_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_harvest_notification)
                .setContentTitle(title).setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setAutoCancel(true).setContentIntent(tap).build()
            manager.notify(NOTIFY_ID_ACTIVITY, notification)
            true
        } catch (e: RuntimeException) {
            Log.w(C.TAG, "Unable to post activity notification", e)
            false
        }
    }

    const val NOTIFY_ID_HEADLESS_PROGRESS = 1006
    internal const val NOTIFY_ID_HEADLESS_RESULT = 1004
    internal const val NOTIFY_ID_HEADLESS_ISLAND_RESULT = 1005
    const val CHANNEL_HEADLESS_PROGRESS = "qqfarm_headless_progress"
    const val CHANNEL_HEADLESS_RESULT = "qqfarm_headless_result"
    const val CHANNEL_HEADLESS_RECORD = "qqfarm_headless_record"

    internal fun cancelPatrolAction(c: Context): Notification.Action {
        val cancel = PendingIntent.getService(c, NOTIFY_ID_HEADLESS_PROGRESS,
            Intent(c, HeadlessPatrolService::class.java).setAction(HeadlessPatrolService.ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Action.Builder(null, "取消", cancel).build()
    }

    internal fun headlessProgress(c: Context): Notification {
        c.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_HEADLESS_PROGRESS, "后台巡检进度", NotificationManager.IMPORTANCE_LOW).apply {
                setSound(null, null); enableVibration(false)
            })
        val builder = Notification.Builder(c, CHANNEL_HEADLESS_PROGRESS)
            .setSmallIcon(R.drawable.ic_harvest_notification).setOngoing(true).setOnlyAlertOnce(true)
            .setContentTitle("QQ农牧场后台巡检中").setContentText("正在离屏静默运行，完成后自动推送结果")
            .addAction(cancelPatrolAction(c))
        if (Build.VERSION.SDK_INT >= 31) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        return builder.build()
    }

    internal fun postHeadlessResultNotification(c: Context, text: String,
                                               title: String = "QQ农牧场后台巡检", failure: Boolean = false,
                                               quiet: Boolean = false) {
        runCatching {
            val manager = c.getSystemService(NotificationManager::class.java)
            val channel = if (quiet) {
                NotificationChannel(CHANNEL_HEADLESS_RECORD, "后台巡检记录", NotificationManager.IMPORTANCE_LOW).apply {
                    setSound(null, null)
                    enableVibration(false)
                    enableLights(false)
                    setShowBadge(false)
                }
            } else {
                NotificationChannel(CHANNEL_HEADLESS_RESULT, "后台巡检结果", NotificationManager.IMPORTANCE_HIGH)
            }
            manager.createNotificationChannel(channel)
            val id = NOTIFY_ID_HEADLESS_RESULT
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            val open = PendingIntent.getActivity(c, id, Intent(c, MainActivity::class.java), flags)
            val window = PendingIntent.getActivity(c, id, FarmLaunchProxyActivity.intent(c, "result")
                .putExtra("extra_force_freeform", true).putExtra("extra_skip_headless", true), flags)
            val builder = Notification.Builder(c, channel.id)
                .setSmallIcon(R.drawable.ic_harvest_notification).setAutoCancel(true).setContentIntent(open)
                .setContentTitle(title).setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
                .addAction(Notification.Action.Builder(null, "小窗打开农场", window).build())
            if (quiet) {
                builder.addExtras(Bundle().apply { putBoolean("miui.enableFloat", false) })
                    .setOnlyAlertOnce(true)
            }
            if (failure) {
                val normal = PendingIntent.getActivity(c, id,
                    Intent(Intent.ACTION_VIEW, Uri.parse(FARM_LAUNCH_URI)).setPackage(C.QQ_PKG), flags)
                builder.addAction(Notification.Action.Builder(null, "点击打开农场", normal).build())
            }
            manager.notify(id, builder.build())
        }.onFailure { Log.w(C.TAG, "Patrol notification: ${it.javaClass.simpleName}") }
    }
}

internal fun formatHeadlessResult(summary: String, nextHarvestAt: Long, nextReason: String,
                                  cloudEnabled: Boolean, cloudSynced: Boolean, cloudError: String,
                                  localEnabled: Boolean): Pair<String, String> {
    val time = java.text.SimpleDateFormat("HH:mm", java.util.Locale.ROOT).format(java.util.Date(nextHarvestAt))
    val detail = if (nextReason.isBlank()) "" else "（$nextReason）"
    val plan = when {
        cloudEnabled && cloudSynced && nextHarvestAt > 0 -> "已预约下次云端提醒：$time$detail"
        cloudEnabled && cloudSynced -> "已同步云端提醒：暂无待成熟计划"
        cloudEnabled -> "云端提醒同步失败（${cloudError.ifBlank { "未知错误" }}）" +
            if (localEnabled && nextHarvestAt > 0) "；已预约本地提醒：$time" else ""
        localEnabled && nextHarvestAt > 0 -> "已预约下次本地提醒：$time$detail"
        else -> "未开启下次收获提醒"
    }
    return "QQ农牧场后台巡检完成" to "本轮：${summary.ifBlank { "已完成巡检，暂无待处理操作" }}\n$plan"
}
