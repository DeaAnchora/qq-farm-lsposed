package io.github.deaanchora.qqfarm

import android.os.SystemClock
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs

object CloudNotifyClient {
    private const val SCHEDULE = "/api/v1/schedule"
    private const val TEST = "/api/v1/test"
    private const val USER_AGENT = "QQFarmHelper/${BuildConfig.VERSION_NAME}"
    private const val MAX_RESPONSE_BYTES = 64 * 1024
    private const val SYNC_TOLERANCE_MS = 10_000L
    private const val RESYNC_INTERVAL_MS = 10 * 60 * 1000L
    private const val LEAD_BUFFER_MS = 5_000L

    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "qqfarm-cloud-notify").apply { isDaemon = true }
    }

    data class TestResult(val success: Boolean, val reason: String = "")
    data class CloudScheduleStatus(
        val success: Boolean,
        val enabled: Boolean = false,
        val scheduled: Boolean = false,
        val harvestAt: Long = 0L,
        val alarmAt: Long = 0L,
        val reason: String = "",
        val farmNextAt: Long = 0L,
        val ranchNextAt: Long = 0L,
        val updatedAt: Long = 0L,
        val lastNotifiedAt: Long = 0L,
        val error: String = ""
    )

    private data class Target(val endpoint: String, val token: String)
    private data class Update(
        val target: Target, val enabled: Boolean, val harvestAt: Long, val reason: String,
        val farmNextAt: Long, val ranchNextAt: Long
    ) {
        fun samePlan(other: Update?): Boolean = other != null && target == other.target &&
            enabled == other.enabled && reason == other.reason && closeTo(harvestAt, other.harvestAt) &&
            closeTo(farmNextAt, other.farmNextAt) && closeTo(ranchNextAt, other.ranchNextAt)

        private fun closeTo(first: Long, second: Long): Boolean =
            (first > 0L) == (second > 0L) && abs(first - second) <= SYNC_TOLERANCE_MS
    }

    // Enqueue state is protected by this object's monitor; successful state is worker-only.
    private var lastQueued: Update? = null
    private var lastQueuedAtMs = 0L
    private var lastSuccessful: Update? = null
    private var lastError = ""
    private var configWarningLogged = false

    fun resolveEndpoint(rawUrl: String, pathSuffix: String): String? {
        if (rawUrl.any { it == '\r' || it == '\n' }) return null
        val trimmed = rawUrl.trim()
        if (trimmed.any { it.isWhitespace() || it.isISOControl() }) return null
        return try {
            val uri = URI(trimmed).parseServerAuthority()
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
            if (scheme != "https" && scheme != "http") return null
            if (uri.host.isNullOrEmpty() || uri.rawUserInfo != null || uri.rawFragment != null ||
                uri.port !in -1..65535 || uri.port == 0 || uri.rawAuthority.endsWith(':')
            ) return null

            val path = uri.rawPath.trimEnd('/').removeSuffix(SCHEDULE) + pathSuffix
            val query = uri.rawQuery?.let { "?$it" }.orEmpty()
            URI("$scheme://${uri.rawAuthority}$path$query").toASCIIString()
        } catch (_: URISyntaxException) {
            null
        }
    }

    @Synchronized
    fun sync(enabled: Boolean, rawUrl: String, token: String, harvestAt: Long, reason: String, farmNextAt: Long, ranchNextAt: Long,
             onResult: ((Boolean, String) -> Unit)? = null) {
        val endpoint = resolveEndpoint(rawUrl, SCHEDULE)
        if (endpoint == null || !validToken(token)) {
            onResult?.invoke(false, "云端地址或凭据无效")
            if (enabled && !configWarningLogged) {
                configWarningLogged = true
                val detail = if (rawUrl.isBlank() || token.isBlank()) "请填写服务器地址和 Token" else "服务器地址或 Token 格式无效"
                executor.execute { LogBus.add("warn", "云端收获提醒未配置：$detail") }
            }
            return
        }
        val target = Target(endpoint, token)
        val update = if (enabled) {
            Update(target, true, harvestAt.coerceAtLeast(0L), reason, farmNextAt.coerceAtLeast(0L), ranchNextAt.coerceAtLeast(0L))
        } else {
            Update(target, false, 0L, "", 0L, 0L)
        }
        enqueue(update, onResult = onResult)
    }

    /** Use the last queued enabled target, even if the module settings have already been cleared. */
    @Synchronized
    fun cancelEnabledPlan() {
        val target = lastQueued?.takeIf { it.enabled }?.target ?: return
        enqueue(Update(target, false, 0L, "", 0L, 0L))
    }

    @Synchronized
    fun cancelSavedPlan(rawUrl: String, token: String) {
        val endpoint = resolveEndpoint(rawUrl, SCHEDULE) ?: return
        if (!validToken(token)) return
        enqueue(Update(Target(endpoint, token), false, 0L, "", 0L, 0L), quiet = true)
    }

    private fun enqueue(update: Update, quiet: Boolean = false, onResult: ((Boolean, String) -> Unit)? = null) {
        val now = SystemClock.elapsedRealtime()
        if (update.samePlan(lastQueued) && now - lastQueuedAtMs < RESYNC_INTERVAL_MS) {
            // This runs after any matching in-flight POST on the same serial worker.
            if (onResult != null) executor.execute {
                if (update.samePlan(lastSuccessful)) onResult(true, "")
                else onResult(false, lastError.ifBlank { "云端尚未确认计划" })
            }
            return
        }
        lastQueued = update
        lastQueuedAtMs = now
        executor.execute {
            val result = runCatching { post(update.target.endpoint, update.target.token, scheduleBody(update)) }
                .getOrElse { TestResult(false, "云端请求失败") }
            lastError = result.reason
            if (!result.success) lastSuccessful = null
            onResult?.invoke(result.success, result.reason)
            if (result.success) {
                val isNew = !update.samePlan(lastSuccessful)
                lastSuccessful = update
                if (isNew && !quiet) {
                    val message = when {
                        !update.enabled -> "已取消云端收获提醒"
                        update.harvestAt <= 0L -> "已同步云端收获提醒：暂无收获计划"
                        else -> {
                            val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(update.harvestAt))
                            val detail = when (update.reason) {
                                "农场作物成熟", "牧场动物产出", "牧场交付完成", "牧场动物成熟" -> update.reason
                                else -> "农牧场成熟"
                            }
                            "已同步云端收获提醒：$time（$detail）"
                        }
                    }
                    LogBus.add("info", message)
                }
            } else if (!quiet) {
                LogBus.add("warn", "云端收获提醒同步失败：${result.reason}")
            }
        }
    }

    private fun scheduleBody(update: Update): String = JSONObject()
        .put("enabled", update.enabled)
        .put("harvest_at", update.harvestAt)
        .put("reason", update.reason)
        .put("farm_next_at", update.farmNextAt)
        .put("ranch_next_at", update.ranchNextAt)
        .put("lead_buffer_ms", LEAD_BUFFER_MS)
        .toString()

    /** Blocking request; call only on a background thread. */
    fun sendTest(rawUrl: String, token: String): TestResult {
        if (rawUrl.isBlank() || token.isBlank()) return TestResult(false, "请填写服务器地址和 Token")
        val endpoint = resolveEndpoint(rawUrl, TEST) ?: return TestResult(false, "服务器地址格式无效")
        if (!validToken(token)) return TestResult(false, "Token 格式无效")
        return post(endpoint, token, "{}")
    }

    fun sendTestAsync(rawUrl: String, token: String, onResult: (TestResult) -> Unit) {
        executor.execute { onResult(sendTest(rawUrl, token)) }
    }

    /** Blocking request; call only on a background thread. */
    fun fetchSchedule(rawUrl: String, token: String): CloudScheduleStatus {
        if (rawUrl.isBlank() || token.isBlank()) return CloudScheduleStatus(false, error = "请填写服务器地址和 Token")
        val endpoint = resolveEndpoint(rawUrl, SCHEDULE) ?: return CloudScheduleStatus(false, error = "服务器地址格式无效")
        if (!validToken(token)) return CloudScheduleStatus(false, error = "Token 格式无效")
        return getSchedule(endpoint, token)
    }

    fun fetchScheduleAsync(rawUrl: String, token: String, onResult: (CloudScheduleStatus) -> Unit) {
        executor.execute { onResult(fetchSchedule(rawUrl, token)) }
    }

    private fun validToken(token: String): Boolean = token.isNotEmpty() && token.all { it in '!'..'~' }

    private fun getSchedule(endpoint: String, token: String): CloudScheduleStatus {
        var connection: HttpURLConnection? = null
        return try {
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).also { connection = it }
            conn.requestMethod = "GET"
            conn.connectTimeout = 6000
            conn.readTimeout = 8000
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", USER_AGENT)
            val code = conn.responseCode
            if (code !in 200..299) return CloudScheduleStatus(false, error = "HTTP $code")
            val body = conn.inputStream.use { readCappedUtf8(it) }
                ?: return CloudScheduleStatus(false, error = "响应过大")
            val json = JSONObject(body)
            if (!json.optBoolean("ok", false)) return CloudScheduleStatus(false, error = "服务返回异常")
            CloudScheduleStatus(
                success = true,
                enabled = json.optBoolean("enabled", false),
                scheduled = json.optBoolean("scheduled", false),
                harvestAt = json.optLong("harvest_at", 0L).coerceAtLeast(0L),
                alarmAt = json.optLong("alarm_at", 0L).coerceAtLeast(0L),
                reason = json.optString("reason", "").trim(),
                farmNextAt = json.optLong("farm_next_at", 0L).coerceAtLeast(0L),
                ranchNextAt = json.optLong("ranch_next_at", 0L).coerceAtLeast(0L),
                updatedAt = json.optLong("updated_at", 0L).coerceAtLeast(0L),
                lastNotifiedAt = json.optLong("last_notified_at", 0L).coerceAtLeast(0L)
            )
        } catch (_: JSONException) {
            CloudScheduleStatus(false, error = "响应格式无效")
        } catch (e: Exception) {
            // Exception messages and response bodies can contain user-supplied credentials.
            CloudScheduleStatus(false, error = e.javaClass.simpleName)
        } finally {
            try {
                connection?.disconnect()
            } catch (_: RuntimeException) {
                // Nothing to recover here.
            }
        }
    }

    private fun readCappedUtf8(stream: InputStream): String? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        var total = 0
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            total += count
            if (total > MAX_RESPONSE_BYTES) return null
            out.write(buffer, 0, count)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun post(endpoint: String, token: String, json: String): TestResult {
        var connection: HttpURLConnection? = null
        return try {
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).also { connection = it }
            conn.requestMethod = "POST"
            conn.connectTimeout = 6000
            conn.readTimeout = 8000
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("User-Agent", USER_AGENT)
            val bytes = json.toByteArray(Charsets.UTF_8)
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            if (code in 200..299) TestResult(true) else TestResult(false, "HTTP $code")
        } catch (e: Exception) {
            // Exception messages and response bodies can contain user-supplied credentials.
            TestResult(false, e.javaClass.simpleName)
        } finally {
            try {
                connection?.disconnect()
            } catch (_: RuntimeException) {
                // Nothing to recover here.
            }
        }
    }
}
