package io.github.deaanchora.qqfarm

import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

data class LogEntry(val time: String, val level: String, val msg: String) {
    override fun toString(): String = "$time $msg"
}

/** 最近 50 条运行日志 + 诊断状态（Java 侧），供悬浮面板展示。 */
object LogBus {

    private val logs = ArrayDeque<LogEntry>(C.MAX_LOG)
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.CHINA)

    fun add(level: String, msg: String) {
        // 同步镜像到 LSPosed 日志：真机排障时可直接在 LSPosed/管理器日志里看到
        try {
            de.robv.android.xposed.XposedBridge.log("[${C.TAG}][$level] $msg")
        } catch (_: Throwable) {
        }
        val entry = LogEntry(synchronized(fmt) { fmt.format(Date()) }, level, msg)
        synchronized(logs) {
            logs.addLast(entry)
            while (logs.size > C.MAX_LOG) logs.removeFirst()
        }
        notifyChanged()
    }

    fun snapshot(): List<LogEntry> = synchronized(logs) { logs.toList() }

    fun clear() {
        synchronized(logs) { logs.clear() }
        notifyChanged()
    }

    fun addListener(l: () -> Unit) {
        listeners.add(l)
    }

    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }

    private fun notifyChanged() {
        for (l in listeners) {
            try {
                l.invoke()
            } catch (t: Throwable) {
                // 忽略 UI 异常
            }
        }
    }
}

/** 协议抓钩与运行状态（Java 侧镜像，来自 JS 上报）。 */
object BridgeState {
    @Volatile var jsReady: Boolean = false
    @Volatile var scriptRuntimeCaptured: Boolean = false
    @Volatile var netControl: Boolean = false
    @Volatile var netControlSource: String = ""
    @Volatile var pbReady: Boolean = false
    @Volatile var mcbootReady: Boolean = false
    @Volatile var systemCaptured: Boolean = false
    @Volatile var moduleCount: Int = 0
    @Volatile var running: Boolean = false
    @Volatile var busy: Boolean = false
    @Volatile var tripped: Boolean = false
    @Volatile var gameConnected: Boolean = false
    @Volatile var nextRunAt: Long = 0L
    @Volatile var nextRunReason: String = ""
    @Volatile var nextHarvestAt: Long = 0L
    @Volatile var nextHarvestReason: String = ""
    @Volatile var farmNextAt: Long = 0L
    @Volatile var ranchNextAt: Long = 0L
    @Volatile var lastSummary: String = ""
    @Volatile var lastDiagJson: String = "{}"
    @Volatile var lastUpdateAt: Long = 0L
    @Volatile var farmRuntimeActive: Boolean = false

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addListener(l: () -> Unit) = listeners.add(l)
    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }

    fun notifyChanged() {
        lastUpdateAt = System.currentTimeMillis()
        for (l in listeners) {
            try {
                l.invoke()
            } catch (t: Throwable) {
            }
        }
    }

    fun diagLine(): String {
        val sb = StringBuilder()
        sb.append("脚本: ").append(if (jsReady) "已运行" else "未响应")
        sb.append(" · ScriptRuntime: ").append(if (scriptRuntimeCaptured) "已捕获" else "未捕获")
        sb.append('\n').append("NetControl: ").append(if (netControl) "已捕获" else "未捕获")
        if (netControl && netControlSource.isNotEmpty()) sb.append(" (").append(netControlSource).append(')')
        sb.append(" · PB: ").append(if (pbReady) "已捕获" else "未捕获")
        sb.append('\n').append("mcboot(牧场): ").append(if (mcbootReady) "已捕获" else "未捕获")
        sb.append(" · System: ").append(if (systemCaptured) "已捕获($moduleCount)" else "未捕获")
        return sb.toString()
    }
}
