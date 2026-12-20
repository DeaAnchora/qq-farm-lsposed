package io.github.deaanchora.qqfarm

import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Session transitions run on the module main thread; shell calls never block it. */
internal object Freeform {
    private const val TTL = 7_200_000L
    private fun prefs(c: Context) = c.getSharedPreferences("window_session", Context.MODE_PRIVATE)
    private fun locked(c: Context) = !c.getSystemService(PowerManager::class.java).isInteractive ||
        c.getSystemService(KeyguardManager::class.java).isKeyguardLocked

    internal fun once(onDone: () -> Unit): () -> Unit {
        val finished = AtomicBoolean()
        return { if (finished.compareAndSet(false, true)) onDone() }
    }

    fun external(c: Context, i: Intent, onDone: () -> Unit = {}) {
        val done = once(onDone)
        var delegated = false
        try {
            val cfg = ConfigStore.loadInApp(c)
            if (!FreeformRules.autoAllowed(cfg.freeformAutoLaunch, cfg.headlessOnAuto) || i.getStringExtra("source_id") != "qq-farm") return
            // source_package, title and body are metadata, not proof of sender identity.
            val url = i.getStringExtra("click_url")
            if (i.getBooleanExtra("is_test", false)) {
                if (!FreeformRules.safe(url)) return
                Log.i(C.TAG, "PN freeform test received")
            }
            val id = i.getLongExtra("event_id", 0L)
            // An exported broadcast must not turn into a privileged launcher for unrelated QQ routes.
            val farmUrl = url?.takeIf { FreeformRules.safe(it) && it.contains(C.FARM_APPID.toString()) &&
                (it.startsWith("mqqapi://microapp/open?") || it.startsWith("mqqapi://miniapp/open?")) }
            auto(c, if (id > 0) "qq-farm:$id" else "", farmUrl, done)
            delegated = true
        } finally {
            if (!delegated) done()
        }
    }

    fun auto(context: Context, key: String, url: String?, onDone: () -> Unit = {}) {
        val done = once(onDone)
        var delegated = false
        try {
            val c = context.applicationContext
            val cfg = ConfigStore.loadInApp(c)
            if (!FreeformRules.autoAllowed(cfg.freeformAutoLaunch, cfg.headlessOnAuto)) return
            val p = prefs(c)
            val now = System.currentTimeMillis()
            val seen = p.getString("seen", "").orEmpty().split('|').filter { it.isNotBlank() }
            if (FreeformRules.duplicate(now, p.getLong("last", 0), key, seen.toSet())) return
            p.edit().putLong("last", now).putString("seen", (seen + key).takeLast(64).joinToString("|")).apply()
            val activeDuration = if (p.getBoolean("auto", false) && p.contains("task")) 180_000L else 60_000L
            if (FreeformRules.live(now, p.getLong("start", 0), activeDuration)) return
            if (!cfg.headlessOnAuto) return fallbackAuto(c, url)
            val main = android.os.Handler(c.mainLooper)
            thread(name = "farm-auto-root") {
                var posted = false
                try {
                    val root = WindowLauncher.hasRootAccess()
                    val started = root && ConfigStore.loadInApp(c).headlessOnAuto && p.getLong("last", 0) == now &&
                        HeadlessPatrolService.startFromBackground(c, url, "auto:$key", allowRootExempt = true)
                    posted = main.post {
                        try {
                            if (started) return@post
                            val latest = ConfigStore.loadInApp(c)
                            if (!FreeformRules.autoAllowed(latest.freeformAutoLaunch, latest.headlessOnAuto) || p.getLong("last", 0) != now) return@post
                            if (latest.freeformAutoLaunch) fallbackAuto(c, url)
                            else HarvestNotifier.postHeadlessResultNotification(c,
                                if (!root) "自动后台巡检需要 Root 权限，请点击打开农场" else "无法启动自动后台巡检，请点击打开农场",
                                title = "QQ农牧场后台巡检", failure = true)
                        } catch (e: RuntimeException) {
                            Log.w(C.TAG, "Auto fallback failed", e)
                        } finally {
                            done()
                        }
                    }
                } catch (e: Exception) {
                    Log.w(C.TAG, "Auto patrol start failed", e)
                } finally {
                    if (!posted) done()
                }
            }
            delegated = true
        } finally {
            if (!delegated) done()
        }
    }

    fun fallbackAuto(c: Context, url: String?) {
        val cfg = ConfigStore.loadInApp(c)
        if (!cfg.freeformAutoLaunch) return
        val now = System.currentTimeMillis()
        val p = prefs(c)
        if (locked(c) && cfg.freeformLockPolicy != "always") {
            if (cfg.freeformLockPolicy == "skip") return
            p.edit().putLong("deferred", now).putString("url", url?.takeIf(FreeformRules::safe)).apply()
            restore(c)
        } else launch(c, url, true, true)
    }

    private var waiting = false
    private val unlock = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = restore(context.applicationContext)
    }

    private fun alarm(c: Context) = PendingIntent.getBroadcast(c, 0,
        Intent(c, WindowWorkReceiver::class.java).setAction("retry"), PendingIntent.FLAG_IMMUTABLE)

    private fun clearWait(c: Context) {
        if (waiting) c.applicationContext.unregisterReceiver(unlock)
        waiting = false
        prefs(c).edit().remove("deferred").remove("url").apply()
        c.getSystemService(AlarmManager::class.java).cancel(alarm(c))
    }

    fun restore(c: Context) {
        val p = prefs(c)
        val start = p.getLong("deferred", 0)
        if (start == 0L) return
        val cfg = ConfigStore.loadInApp(c)
        val now = System.currentTimeMillis()
        if (!cfg.freeformAutoLaunch || cfg.freeformLockPolicy == "skip" || !FreeformRules.live(now, start, TTL)) {
            clearWait(c)
        } else if (!locked(c) || cfg.freeformLockPolicy == "always") {
            launch(c, p.getString("url", null), true, true)
        } else {
            if (!waiting) {
                val filter = IntentFilter(Intent.ACTION_USER_PRESENT).apply { addAction(Intent.ACTION_SCREEN_ON) }
                if (Build.VERSION.SDK_INT >= 33) c.applicationContext.registerReceiver(unlock, filter, Context.RECEIVER_NOT_EXPORTED)
                else c.applicationContext.registerReceiver(unlock, filter)
                waiting = true
            }
            // An inexact, non-waking retry restores the dynamic receiver after process reclamation.
            c.getSystemService(AlarmManager::class.java).set(AlarmManager.RTC, minOf(start + TTL, now + 120_000), alarm(c))
        }
    }

    fun cancelSession(c: Context) {
        clearWait(c)
        prefs(c).edit().remove("start").remove("task").remove("closing").remove("auto").apply()
    }

    fun prepareLaunch(c: Context) {
        clearWait(c)
        // Older versions disabled this component when local reminders were disabled.
        val receiver = android.content.ComponentName(c, HarvestAlarmReceiver::class.java)
        val pm = c.packageManager
        if (pm.getComponentEnabledSetting(receiver) == android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED) {
            pm.setComponentEnabledSetting(receiver, android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                android.content.pm.PackageManager.DONT_KILL_APP)
        }
    }

    fun launch(c: Context, raw: String?, auto: Boolean, window: Boolean, done: () -> Unit = {}) {
        val url = raw?.takeIf(FreeformRules::safe) ?: HarvestNotifier.FARM_LAUNCH_URI
        prepareLaunch(c)
        val start = if (window) System.currentTimeMillis() else 0L
        prefs(c).edit().putLong("start", start).putBoolean("auto", auto).remove("task").remove("closing").apply()
        if (window && WindowLauncher.isHyperOsOrMiui()) {
            val request = work(c, "open", start).putExtra("url", url).putExtra("auto", auto)
            if (auto) {
                c.sendBroadcast(request)
            } else {
                // Keep the proxy foreground until the unprivileged fallback has run.
                thread(name = "farm-launch") {
                    try {
                        perform(c, request)
                    } finally {
                        android.os.Handler(c.mainLooper).post { done() }
                    }
                }
                return
            }
        } else {
            val started = WindowLauncher.open(c, url, window, auto)
            if (window) verifyLater(c, start, url, started)
        }
        done()
    }

    private fun verifyLater(c: Context, start: Long, url: String, started: Boolean) {
        c.sendBroadcast(work(c, "verify", start).putExtra("started", started).putExtra("url", url))
    }

    private fun work(c: Context, cmd: String, start: Long) = Intent(c, WindowWorkReceiver::class.java)
        .setAction(cmd).putExtra("start", start).addFlags(Intent.FLAG_RECEIVER_FOREGROUND)

    fun receipt(c: Context, i: Intent): Long {
        val p = prefs(c)
        val start = p.getLong("start", 0)
        val now = System.currentTimeMillis()
        val task = i.getIntExtra("task_id", -1)
        val cfg = ConfigStore.loadInApp(c)
        val auto = p.getBoolean("auto", false) && cfg.freeformAutoLaunch
        if (task <= 0 || !FreeformRules.live(now, start, 180_000)) return 0
        if (i.action == FreeformRules.ENTER) {
            if (p.contains("task") || !FreeformRules.live(now, start, 60_000)) return 0
            p.edit().putInt("task", task).apply()
            if (cfg.freeformWindowStyle in setOf("mini", "pin")) {
                c.sendBroadcast(work(c, cfg.freeformWindowStyle, start).putExtra("task", task))
            }
            return if (auto) start else 0
        }
        if (i.getLongExtra("session", 0) != start || p.getInt("task", -1) != task || p.getBoolean("closing", false)) return 0
        if (auto && cfg.freeformAutoClose) {
            p.edit().putBoolean("closing", true).apply()
            c.sendBroadcast(work(c, "exit", start).putExtra("task", task))
        } else p.edit().remove("start").apply()
        return 0
    }

    fun perform(c: Context, i: Intent) {
        val p = prefs(c)
        val start = i.getLongExtra("start", 0)
        val cmd = i.action ?: return
        fun current() = start > 0 && start == p.getLong("start", 0)
        if (!current()) return
        if (cmd == "open") {
            val url = i.getStringExtra("url") ?: return
            val started = WindowLauncher.open(c, url, true, i.getBooleanExtra("auto", false), ::current)
            if (current()) verifyLater(c, start, url, started)
            return
        }
        if (cmd == "verify") {
            WindowLauncher.verify(c, i.getStringExtra("url") ?: return, i.getBooleanExtra("started", false)) {
                current() && FreeformRules.live(System.currentTimeMillis(), start, 15_000)
            }
            return
        }
        if (cmd == "exit") Thread.sleep(5000)
        val cfg = ConfigStore.loadInApp(c)
        val task = i.getIntExtra("task", -1)
        val now = System.currentTimeMillis()
        if (!current() || task != p.getInt("task", -1)) return
        if (cmd == "exit") {
            if (!FreeformRules.canClose(now, start, p.getBoolean("auto", false), cfg.freeformAutoLaunch && cfg.freeformAutoClose,
                    task, p.getInt("task", -1))) return
        } else if (!FreeformRules.live(now, start, 60_000)) return
        WindowLauncher.control(c, cmd, task, cfg.freeformCorner.coerceIn(1, 4))
        if (cmd == "exit") android.os.Handler(c.mainLooper).post {
            if (current()) p.edit().remove("start").remove("task").remove("closing").apply()
        }
    }
}

class WindowWorkReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        if (intent.action == "retry") return Freeform.restore(app)
        val pending = goAsync()
        thread(name = "farm-window") {
            try {
                Freeform.perform(app, intent)
            } catch (e: Throwable) {
                Log.w(C.TAG, "Window ${intent.action}: ${e.javaClass.simpleName}")
            } finally {
                pending.finish()
            }
        }
    }
}
