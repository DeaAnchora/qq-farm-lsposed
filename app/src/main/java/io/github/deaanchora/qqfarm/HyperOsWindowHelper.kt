package io.github.deaanchora.qqfarm

import android.graphics.Rect
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Also loaded directly from this APK by app_process. No application or Xposed dependencies. */
object HyperOsWindowHelper {
    const val UTILS = "android.util.MiuiMultiWindowUtils"
    const val MANAGER = "miui.app.MiuiFreeFormManager"

    internal fun command(vararg args: String, timeoutMs: Long = 3000): String {
        val process = ProcessBuilder(*args).redirectErrorStream(true).start()
        val output = StringBuffer()
        val reader = thread(isDaemon = true) {
            runCatching { process.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { if (output.length < 512000) output.append(it).append('\n') }
            } }
        }
        if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            error("Window command timed out")
        }
        reader.join(300)
        check(process.exitValue() == 0)
        return output.toString()
    }

    private fun Any.field(name: String) = javaClass.getField(name).get(this)
    private fun Any.id() = field("stackId") as Int
    private fun stack(task: Int?): Any? {
        val stacks = Class.forName(MANAGER).getMethod("getAllFreeFormStackInfosOnDisplay", Int::class.java)
            .invoke(null, 0) as Iterable<*>
        return stacks.filterNotNull().singleOrNull {
            it.field("packageName") == C.QQ_PKG && (task == null || task == it.id())
        }
    }

    internal fun visible() = stack(null) != null

    private fun locked(): Boolean {
        val top = command("dumpsys", "activity", "activities").lineSequence().filter {
            it.contains("ResumedActivity") || it.contains("topResumedActivity") || it.contains("mFocusedApp")
        }.toList()
        if (top.any { it.contains("AppLockActivity") }) return true
        val activities = command("dumpsys", "activity", "top").lineSequence()
            .filter { it.trimStart().startsWith("ACTIVITY ") }.toList()
        return (top.isEmpty() && activities.isEmpty()) || activities.any { it.contains("AppLockActivity") }
    }

    internal fun mini(task: Int, corner: Int) {
        val info = checkNotNull(stack(task))
        if (info.field("windowState") == 1 || info.field("inPinMode") == true) return
        val integer = Int::class.java
        val atm = runCatching {
            val service = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)
            Class.forName("android.app.IActivityTaskManager").getMethod("launchMiniFreeFormWindowVersion2",
                integer, integer, String::class.java, Rect::class.java).invoke(service, task, corner, "qqfarm_auto", Rect())
        }
        if (atm.isSuccess && atm.getOrNull() != false) return
        for (name in listOf("startSmallFreeformVersion2", "startSmallFreeform")) {
            for (method in Class.forName(UTILS).methods.filter { it.name == name }) {
                val args = when (method.parameterTypes.toList()) {
                    listOf(integer, integer, String::class.java, Rect::class.java) -> arrayOf(task, corner, "qqfarm_auto", Rect())
                    listOf(integer, integer, String::class.java) -> arrayOf(task, corner, "qqfarm_auto")
                    listOf(integer, integer) -> arrayOf(task, corner)
                    listOf(integer) -> arrayOf(task)
                    else -> continue
                }
                if (runCatching { method.invoke(null, *args) != false }.getOrDefault(false)) return
            }
        }
        error("No mini window API available")
    }

    private fun pin(task: Int) {
        Thread.sleep(450)
        val info = stack(task) ?: return
        if (info.field("inPinMode") == true || info.field("windowState") != 1) return
        val bounds = info.field("smallWindowBounds") as? Rect ?: return
        if (bounds.isEmpty) return
        val width = Regex("(\\d+)x\\d+").findAll(command("wm", "size")).lastOrNull()?.groupValues?.get(1)?.toInt() ?: return
        val x = bounds.centerX()
        val y = bounds.centerY().toString()
        if (x !in 1 until width || locked() || stack(task)?.field("smallWindowBounds") != bounds) return
        val edge = if (x < width / 2) -60 else width + 60
        command("input", "swipe", x.toString(), y, edge.toString(), y, "180")
    }

    @JvmStatic fun main(args: Array<String>) {
        val cmd = args.firstOrNull() ?: return
        val task = args.getOrNull(if (cmd == "exit") 1 else 2)?.toInt()
        val info = stack(task)
        if (cmd == "status") {
            val lock = locked()
            println("AppLockActivity=$lock stackId=${info?.id()} windowState=${info?.field("windowState")} " +
                "inPinMode=${info?.field("inPinMode")} smallWindowBounds=${info?.field("smallWindowBounds")}")
            return
        }
        val id = info?.id() ?: return
        if (locked()) return
        when (cmd) {
            "mini", "pin" -> {
                mini(id, args.getOrNull(1)?.toInt()?.takeIf { it in 1..4 } ?: 2)
                if (cmd == "pin") runCatching { pin(id) }
            }
            "exit" -> command("dumpsys", "activity", "service", "SystemUIService", "WMShell",
                "miuifreeform", "exitFreeformTask", id.toString())
        }
    }
}
