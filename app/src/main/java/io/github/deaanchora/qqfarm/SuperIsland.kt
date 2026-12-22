package io.github.deaanchora.qqfarm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.util.Log
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

private const val PIC = "miui.focus.pic_qqfarm"
private const val NATIVE_CHANNEL = "qqfarm_headless_island"
private const val SHELL_CHANNEL = "qqfarm_patrol_island"
private const val SHELL_ID = 20261220
private const val SHELL = "com.android.shell"

internal data class IslandPayload(
    val mode: String,
    val pill: String = "",
    val detail: String = "",
    val title: String = "QQ农牧场后台巡检",
    val subTitle: String = ""
) {
    init { require(mode in setOf("starting", "launching", "running", "done", "error", "cancel")) }
    val result get() = mode == "done" || mode == "error"
    val timeoutMs get() = if (result) 12_000L else 120_000L
    val islandTimeoutMs get() = if (result) 12_000L else 120_000L

    // Keep the complete wire structure testable without Android's JSONObject stub.
    fun focusParams(timeout: Long = timeoutMs, islandTimeout: Long = islandTimeoutMs): Map<String, Any> {
        val pic = mapOf("type" to 1, "pic" to PIC)
        val base = mutableMapOf<String, Any>("type" to 1, "title" to title, "content" to detail)
        if (subTitle.isNotBlank()) base["subTitle"] = subTitle
        val island = mutableMapOf<String, Any>(
            "islandProperty" to 1,
            "bigIslandArea" to mapOf(
                "imageTextInfoLeft" to mapOf("type" to 1, "picInfo" to pic),
                "imageTextInfoRight" to mapOf("type" to 2, "textInfo" to mapOf("title" to pill))
            ),
            "smallIslandArea" to mapOf("picInfo" to pic)
        )
        if (islandTimeout > 0) island["islandTimeout"] = (islandTimeout + 999L) / 1000L
        val params = mutableMapOf<String, Any>(
            "protocol" to 1, "business" to "qqfarm_patrol", "updatable" to true,
            "enableFloat" to false, "islandFirstFloat" to false,
            "ticker" to pill, "tickerPic" to PIC, "aodTitle" to pill, "aodPic" to PIC,
            "baseInfo" to base, "picInfo" to pic, "param_island" to island
        )
        if (timeout > 0) params["timeout"] = (timeout + 59_999L) / 60_000L
        return mapOf("param_v2" to params)
    }

    fun encode(): String = JSONObject().put("mode", mode).put("title", title).put("pill", pill)
        .put("detail", detail).put("subTitle", subTitle).toString()
}

internal fun formatHeadlessIsland(summary: String, nextHarvestAt: Long, detail: String,
                                  cloudEnabled: Boolean, cloudSynced: Boolean, cloudError: String,
                                  localEnabled: Boolean): IslandPayload {
    val time = SimpleDateFormat("HH:mm", Locale.ROOT).format(Date(nextHarvestAt))
    val suffix = if (detail.isBlank()) "" else "（$detail）"
    val (pill, sub) = when {
        cloudEnabled && !cloudSynced -> "云端失败" to "云端同步失败（${cloudError.ifBlank { "未知错误" }}）"
        cloudEnabled && nextHarvestAt > 0 -> "下次 $time" to "已预定云端提醒 $time$suffix"
        cloudEnabled -> "巡检完成" to "已同步云端提醒：暂无计划"
        localEnabled && nextHarvestAt > 0 -> "下次 $time" to "已预定本地提醒 $time$suffix"
        else -> "巡检完成" to "已完成巡检"
    }
    return IslandPayload("done", pill, "本轮：${summary.ifBlank { "已完成巡检，暂无待处理操作" }}", "后台巡检完成", sub)
}

private fun badge(mode: String): Icon {
    val bitmap = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888)
    val c = Canvas(bitmap)
    val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; strokeCap = Paint.Cap.ROUND }
    c.drawRoundRect(6f, 6f, 186f, 186f, 44f, 44f, p)
    p.color = 0xff78c744.toInt()
    c.drawPath(Path().apply {
        moveTo(92f, 112f); quadTo(38f, 120f, 30f, 64f); quadTo(91f, 60f, 92f, 112f)
    }, p)
    p.color = 0xff169452.toInt()
    c.drawPath(Path().apply {
        moveTo(93f, 96f); quadTo(86f, 37f, 158f, 32f); quadTo(158f, 99f, 93f, 96f)
    }, p)
    p.strokeWidth = 11f
    c.drawLine(94f, 92f, 94f, 146f, p)
    c.drawLine(64f, 146f, 116f, 146f, p)
    p.color = Color.WHITE
    c.drawCircle(151f, 151f, 33f, p)
    p.color = when (mode) {
        "done" -> 0xff169452.toInt()
        "error" -> 0xffd93025.toInt()
        else -> 0xff1967d2.toInt()
    }
    c.drawCircle(151f, 151f, 27f, p)
    p.color = Color.WHITE
    p.style = Paint.Style.STROKE
    p.strokeWidth = 6f
    when (mode) {
        "done" -> {
            c.drawLine(138f, 151f, 147f, 160f, p)
            c.drawLine(147f, 160f, 164f, 142f, p)
        }
        "error" -> {
            c.drawLine(151f, 138f, 151f, 154f, p)
            c.drawPoint(151f, 164f, p)
        }
        else -> c.drawArc(137f, 137f, 165f, 165f, -60f, 250f, false, p)
    }
    return Icon.createWithBitmap(bitmap)
}

private fun channel(id: String, name: String) = NotificationChannel(id, name, NotificationManager.IMPORTANCE_DEFAULT).apply {
    setSound(null, null)
    enableVibration(false)
    enableLights(false)
    setShowBadge(false)
}

private fun IslandPayload.notification(c: Context, channel: String): Notification {
    val icon = badge(mode)
    val extras = Bundle().apply {
        putBundle("miui.focus.pics", Bundle().apply { putParcelable(PIC, icon) })
        putString("miui.focus.param", JSONObject(focusParams()).toString())
    }
    val body = listOf(subTitle, detail).filter { it.isNotBlank() }.joinToString("\n")
    val builder = Notification.Builder(c, channel)
        .setSmallIcon(icon).setLargeIcon(icon).addExtras(extras)
        .setContentTitle(title).setContentText(body).setStyle(Notification.BigTextStyle().bigText(body))
        .setOngoing(!result).setAutoCancel(result).setOnlyAlertOnce(true).setTimeoutAfter(timeoutMs)
    if (result) runCatching {
        val intent = Intent().setClassName(C.MODULE_PKG, "${C.MODULE_PKG}.FarmLaunchProxyActivity")
            .putExtra("extra_force_freeform", true).putExtra("extra_skip_headless", true)
            .putExtra("extra_source", "island_result")
        builder.setContentIntent(PendingIntent.getActivity(c, SHELL_ID, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
    } else if (channel == NATIVE_CHANNEL) {
        builder.addAction(HarvestNotifier.cancelPatrolAction(c))
    }
    return builder.build()
}

/** One instance per patrol. Keep the route stable so completion replaces shell progress. */
internal class SuperIsland(private val context: Context) {
    private enum class Route { NONE, NATIVE, SHELL }
    private val route by lazy {
        when {
            !isSupported(context) -> Route.NONE
            WindowLauncher.hasRootAccess() -> Route.SHELL
            canShowNativeFocus(context) -> Route.NATIVE
            else -> Route.NONE
        }
    }
    @Volatile private var finished = false
    private var shellStarted = false

    fun progress(payload: IslandPayload) {
        worker.execute {
            runCatching { if (!finished) deliver(payload) }
        }
    }

    // Called only by the display close worker, never the Android main thread.
    fun finish(payload: IslandPayload): Boolean {
        finished = true
        val pending = worker.submit<Boolean> { deliver(payload) }
        return try {
            pending.get(4000, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            pending.cancel(true)
            false
        }
    }

    private fun deliver(payload: IslandPayload): Boolean {
        val path = route
        if (Thread.currentThread().isInterrupted || (finished && !payload.result && payload.mode != "cancel")) return false
        return when (path) {
            Route.NONE -> false
            Route.NATIVE -> postNative(payload)
            Route.SHELL -> {
                if (payload.mode == "cancel" && !shellStarted) return true
                shellStarted = true
                postShell(payload) || (canShowNativeFocus(context) && postNative(payload))
            }
        }
    }

    private fun postNative(payload: IslandPayload): Boolean {
        // stopForeground removes native progress; results must have their own ID.
        if (payload.mode == "cancel") return true
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return false
        manager.createNotificationChannel(channel(NATIVE_CHANNEL, "后台巡检超级岛"))
        if (manager.getNotificationChannel(NATIVE_CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return false
        val notification = payload.notification(context, NATIVE_CHANNEL)
        if (Thread.currentThread().isInterrupted || (finished && !payload.result)) return false
        manager.notify(if (payload.result) HarvestNotifier.NOTIFY_ID_HEADLESS_ISLAND_RESULT
            else HarvestNotifier.NOTIFY_ID_HEADLESS_PROGRESS, notification)
        return true
    }

    private fun postShell(payload: IslandPayload): Boolean {
        val cmd = "CLASSPATH=${WindowLauncher.quote(context.applicationInfo.sourceDir)} " +
            "app_process /system/bin ${SuperIslandHelper::class.java.name}"
        val process = ProcessBuilder("su", "2000", "-c", cmd).redirectErrorStream(true).start()
        try {
            process.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(payload.encode()); it.newLine() }
            val waitMs = if (payload.result) 3500L else 2500L
            if (!process.waitFor(waitMs, TimeUnit.MILLISECONDS)) {
                Log.w(C.TAG, "SuperIsland shell timed out after ${waitMs}ms")
                return false
            }
            val exit = process.exitValue()
            if (exit != 0) Log.w(C.TAG, "SuperIsland shell exited $exit")
            return exit == 0
        } finally {
            if (process.isAlive) process.destroyForcibly()
            process.inputStream.close()
        }
    }

    companion object {
        private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "farm-island").apply { isDaemon = true } }

        private fun isSupported(c: Context): Boolean {
            if (!WindowLauncher.isHyperOsOrMiui()) return false
            val cr = c.contentResolver
            fun setting(key: String, matches: (Int) -> Boolean) =
                matches(runCatching { Settings.Global.getInt(cr, key, 0) }.getOrDefault(0)) ||
                matches(runCatching { Settings.System.getInt(cr, key, 0) }.getOrDefault(0))
            return setting("support_dynamic_island") { it == 1 } || setting("notification_focus_protocol") { it >= 1 }
        }

        private fun canShowNativeFocus(c: Context) = runCatching {
            c.contentResolver.call(Uri.parse("content://miui.statusbar.notification.public"), "canShowFocus", null,
                Bundle().apply { putString("package", c.packageName) })?.getBoolean("canShowFocus", false) == true
        }.getOrDefault(false)
    }
}

/** app_process entry point. Only the patrol text/state comes from stdin. */
object SuperIslandHelper {
    @JvmStatic fun main(args: Array<String>) {
        val success = runCatching {
            check(android.os.Process.myUid() == 2000)
            val data = JSONObject(requireNotNull(System.`in`.bufferedReader(Charsets.UTF_8).readLine()))
            post(IslandPayload(data.getString("mode"), data.getString("pill"), data.getString("detail"),
                data.getString("title"), data.getString("subTitle")))
        }.isSuccess
        exitProcess(if (success) 0 else 1)
    }

    @Suppress("DEPRECATION")
    private fun shellContext(): Context {
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
        val at = Class.forName("android.app.ActivityThread")
        val thread = at.getMethod("currentActivityThread").invoke(null) ?: at.getMethod("systemMain").invoke(null)
        val system = at.getMethod("getSystemContext").invoke(thread) as Context
        return system.createPackageContext(SHELL, 0)
    }

    private fun post(payload: IslandPayload) {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            .invoke(null, "notification")
        val api = "android.app.INotificationManager"
        val manager = Class.forName("$api\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        val methods = Class.forName(api).methods
        fun call(name: String, vararg args: Any): Any? {
            val method = methods.firstOrNull { m ->
                m.name == name && m.parameterCount == args.size && m.parameterTypes.withIndex().all { (i, type) ->
                    type.isInstance(args[i]) || (type == Integer.TYPE && args[i] is Int)
                }
            } ?: throw NoSuchMethodException(name)
            return method.invoke(manager, *args)
        }
        if (payload.mode == "cancel") {
            call("cancelNotificationWithTag", SHELL, SHELL, SHELL_CHANNEL, SHELL_ID, 0)
            return
        }
        val context = shellContext()
        val slice = Class.forName("android.content.pm.ParceledListSlice").getConstructor(List::class.java)
            .newInstance(listOf(channel(SHELL_CHANNEL, "QQ农牧场后台巡检")))
        try {
            call("createNotificationChannels", SHELL, slice)
        } catch (_: NoSuchMethodException) {
            call("createNotificationChannelsForPackage", SHELL, 2000, slice)
        }
        val notification = payload.notification(context, SHELL_CHANNEL)
        check(call("enqueueNotificationWithTag", SHELL, SHELL, SHELL_CHANNEL, SHELL_ID, notification, 0) != false)
    }
}
