package io.github.deaanchora.qqfarm

import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log

class FarmLaunchProxyActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return finish()
        val cfg = ConfigStore.loadInApp(this)
        val window = intent.getBooleanExtra("extra_force_freeform", false)
        val skipHeadless = intent.getBooleanExtra("extra_skip_headless", false)
        val url = intent.getStringExtra("extra_click_url")
        fun fallback() = Freeform.launch(this, url, false, cfg.freeformOnClick || window) { finish() }
        if (!FreeformRules.headless(cfg.headlessOnClick, intent.getBooleanExtra("extra_force_headless", false), skipHeadless)) {
            return fallback()
        }
        kotlin.concurrent.thread(name = "farm-click-root") {
            val root = WindowLauncher.hasRootAccess()
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (root && HeadlessPatrolService.start(this, url, "click")) finish() else fallback()
            }
        }
    }

    companion object {
        fun intent(context: Context, source: String) = Intent(context, FarmLaunchProxyActivity::class.java)
            .setAction("${C.MODULE_PKG}.ACTION_OPEN_FARM_FREEFORM").putExtra("extra_source", source)
    }
}

internal object WindowLauncher {
    private val vendors = listOf(HyperOsWindowHelper.UTILS, HyperOsWindowHelper.MANAGER)
    fun isHyperOsOrMiui() = vendors.any { runCatching { Class.forName(it) }.isSuccess } ||
        listOf("ro.mi.os.version.name", "ro.miui.ui.version.name").any { key ->
            runCatching { Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
                .invoke(null, key)?.toString()?.isNotBlank() == true }.getOrDefault(false)
        }

    private fun options(context: Context): ActivityOptions {
        if (isHyperOsOrMiui()) for (vendor in vendors) {
            val opt = runCatching {
                Class.forName(vendor).getMethod("getActivityOptions", Context::class.java, String::class.java,
                    Boolean::class.java, Boolean::class.java).invoke(null, context, C.QQ_PKG, true, false) as? ActivityOptions
            }.getOrNull()
            if (opt != null) return opt
        }
        val dm = context.resources.displayMetrics
        return ActivityOptions.makeBasic().apply {
            runCatching { javaClass.getMethod("setLaunchWindowingMode", Int::class.java).invoke(this, 5) }
            launchBounds = Rect(dm.widthPixels / 5, dm.heightPixels / 5, dm.widthPixels * 4 / 5, dm.heightPixels * 4 / 5)
        }
    }

    private var rootGranted = false
    private var rootUntil = 0L

    @Synchronized
    fun hasRootAccess(): Boolean {
        if (SystemClock.elapsedRealtime() < rootUntil) return rootGranted
        rootGranted = runCatching {
            val id = HyperOsWindowHelper.command("su", "-c", "id", timeoutMs = 1500)
            Regex("""(?m)^uid=0\b""").containsMatchIn(id)
        }.getOrDefault(false)
        rootUntil = SystemClock.elapsedRealtime() + if (rootGranted) 15_000L else 1000L
        return rootGranted
    }

    private fun rootOpen(url: String): Boolean {
        if (!FreeformRules.safe(url)) return false
        return runCatching {
            val output = su("am start --windowingMode 5 -a android.intent.action.VIEW -d ${quote(url)} -p ${C.QQ_PKG}")
            // am can report a resolution failure even with a zero exit code.
            output.lineSequence().none { it.trimStart().startsWith("Error", ignoreCase = true) }
        }.getOrDefault(false)
    }

    fun open(context: Context, url: String, window: Boolean, auto: Boolean, current: () -> Boolean = { true }): Boolean {
        if (window && isHyperOsOrMiui() && hasRootAccess() && current() && rootOpen(url)) return true
        if (!current()) return false
        return openNormally(context, url, window, auto)
    }

    private fun openNormally(context: Context, url: String, window: Boolean, auto: Boolean): Boolean = runCatching {
        val target = Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage(C.QQ_PKG).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val opts = if (window) options(context) else null
        if (auto && opts != null) runCatching {
            opts.javaClass.getMethod("setPendingIntentBackgroundActivityStartMode", Int::class.java).invoke(opts, 1)
        }
        context.startActivity(target, opts?.toBundle())
    }.onFailure { Log.w(C.TAG, "QQ launch: ${it.javaClass.simpleName}") }.isSuccess

    fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
    private fun su(command: String) = HyperOsWindowHelper.command("su", "-c", command)
    private fun helper(context: Context, command: String) = su("CLASSPATH=${quote(context.applicationInfo.sourceDir)} " +
        "app_process /system/bin ${HyperOsWindowHelper::class.java.name} $command")

    fun verify(context: Context, url: String, started: Boolean, current: () -> Boolean) {
        if (started) {
            Thread.sleep(1800)
            if (!current()) return
            if (isHyperOsOrMiui()) {
                if (runCatching { HyperOsWindowHelper.visible() }.getOrDefault(false)) return
                if (!hasRootAccess() || !current()) return
                val status = helper(context, "status")
                if (!FreeformRules.missingStack(status)) return
            } else {
                val tasks = su("dumpsys activity activities")
                if (tasks.contains("AppLockActivity") || tasks.lineSequence().any {
                        it.contains(C.QQ_PKG) && it.contains("mode=freeform", ignoreCase = true)
                    }) return
            }
        }
        if (hasRootAccess() && current()) rootOpen(url)
    }

    fun control(context: Context, cmd: String, task: Int, corner: Int) {
        require(task > 0 && cmd in setOf("mini", "pin", "exit"))
        if (cmd != "exit") {
            val mini = runCatching { HyperOsWindowHelper.mini(task, corner) }
            if (mini.isSuccess && cmd == "mini") return
        }
        helper(context, if (cmd == "exit") "exit $task" else "$cmd $corner $task")
    }
}
