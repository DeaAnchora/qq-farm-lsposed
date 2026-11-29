package io.github.deaanchora.qqfarm

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock

/** 仅在 QQ 小程序宿主存活期间补偿 JS 定时器在熄屏后的延迟。 */
object SmartScheduler {
    private const val FALLBACK_WINDOW_MS = 15 * 60 * 1000L
    private const val TARGET_TOLERANCE_MS = 3000L
    private const val FIRE_DEBOUNCE_MS = 5000L
    private val main = Handler(Looper.getMainLooper())
    private val action = "io.github.deaanchora.qqfarm.ACTION_SMART_WAKE.${Process.myPid()}"

    // All mutable scheduler state is confined to the main looper.
    private var registeredContext: Context? = null
    private var alarm: PendingIntent? = null
    private var alarmManager: AlarmManager? = null
    private var targetAt = 0L
    private var armedAt = 0L
    private var reason = ""
    private var firedAt = 0L
    private var lastDispatch = -FIRE_DEBOUNCE_MS
    private var fallbackArmed = false
    private val fallback = Runnable {
        fallbackArmed = false
        onWake()
    }
    private val resume = Runnable { dispatch("resume_due", BridgeState.nextRunAt, BridgeState.nextRunReason) }
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == action) onWake()
        }
    }

    fun sync(context: Context?, running: Boolean, targetAtMs: Long, reason: String) {
        main.post {
            if (running != BridgeState.running || targetAtMs != BridgeState.nextRunAt) return@post
            if (!running || targetAtMs <= 0L) {
                clearSchedule()
                return@post
            }
            val ctx = context?.applicationContext ?: context
            targetAt = targetAtMs
            this.reason = reason
            if (firedAt == targetAtMs) return@post
            if (armedAt == 0L || kotlin.math.abs(armedAt - targetAtMs) > TARGET_TOLERANCE_MS) {
                clearAlarm()
                arm(ctx)
            } else {
                armFallback()
            }
        }
    }

    private fun arm(context: Context?) {
        armedAt = targetAt
        val triggerAt = maxOf(targetAt, System.currentTimeMillis())
        if (context != null && ensureReceiver(context)) {
            try {
                val am = context.getSystemService(AlarmManager::class.java)
                if (am != null) {
                    val pi = PendingIntent.getBroadcast(
                        context, 0, Intent(action).setPackage(context.packageName), PendingIntent.FLAG_IMMUTABLE
                    )
                    alarmManager = am
                    alarm = pi
                    val exact = try {
                        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
                    } catch (_: SecurityException) { false }
                    if (exact) {
                        try {
                            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                        } catch (_: SecurityException) {
                            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                        }
                    } else {
                        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                    }
                }
            } catch (e: RuntimeException) {
                LogBus.add("warn", "无法设置原生唤醒闹钟，将使用脚本定时与恢复检查：${e.javaClass.simpleName}")
            }
        }
        armFallback()
    }

    private fun ensureReceiver(context: Context): Boolean {
        if (registeredContext != null) return true
        return try {
            val filter = IntentFilter(action)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter)
            }
            registeredContext = context
            true
        } catch (e: RuntimeException) {
            LogBus.add("warn", "无法注册原生唤醒接收器：${e.javaClass.simpleName}")
            false
        }
    }

    private fun armFallback() {
        if (fallbackArmed || firedAt == targetAt) return
        val delay = targetAt - System.currentTimeMillis()
        if (delay <= FALLBACK_WINDOW_MS) {
            fallbackArmed = main.postDelayed(fallback, delay.coerceAtLeast(0L))
        }
    }

    private fun onWake() {
        if (targetAt <= 0L || firedAt == targetAt || targetAt != BridgeState.nextRunAt) return
        if (System.currentTimeMillis() < targetAt) {
            // A deduplicated alarm (or a queued broadcast) may still fire for the old target.
            clearAlarm()
            arm(registeredContext)
            return
        }
        if (dispatch("alarm", targetAt, reason)) clearAlarm()
    }

    private fun isDue(at: Long, tolerance: Long = 0L): Boolean =
        ScriptBridge.isInjected() && BridgeState.running && !BridgeState.busy &&
            at > 0L && at == BridgeState.nextRunAt && System.currentTimeMillis() >= at - tolerance

    private fun dispatch(source: String, at: Long, reason: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (!isDue(at) || firedAt == at || now - lastDispatch < FIRE_DEBOUNCE_MS) return false
        lastDispatch = now
        if (source == "alarm") LogBus.add("info", "到点自动唤醒（$reason），开始执行收获巡检")
        if (!ScriptBridge.requestRunOnce(source)) return false
        firedAt = at
        return true
    }

    fun checkDueOnResume() {
        main.post {
            if (isDue(BridgeState.nextRunAt, 1000L)) {
                main.removeCallbacks(resume)
                main.postDelayed(resume, 1500L)
            }
        }
    }

    private fun clearAlarm() {
        main.removeCallbacks(fallback)
        fallbackArmed = false
        alarm?.let { pi ->
            try { alarmManager?.cancel(pi) } catch (_: RuntimeException) { }
            try { pi.cancel() } catch (_: RuntimeException) { }
        }
        alarm = null
        alarmManager = null
        armedAt = 0L
    }

    private fun clearSchedule() {
        clearAlarm()
        main.removeCallbacks(resume)
        targetAt = 0L
        firedAt = 0L
        reason = ""
    }

    @Suppress("UNUSED_PARAMETER") // Unregister on the exact context used for registration.
    fun cancel(context: Context?) {
        main.post {
            clearSchedule()
            lastDispatch = -FIRE_DEBOUNCE_MS
            registeredContext?.let { ctx ->
                try { ctx.unregisterReceiver(receiver) } catch (_: RuntimeException) { }
            }
            registeredContext = null
        }
    }
}
