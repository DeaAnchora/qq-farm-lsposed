package io.github.deaanchora.qqfarm

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import java.io.File
import kotlin.concurrent.thread
import kotlin.system.exitProcess

internal object HostFreezeGuard {
    private val defaultRoots = listOf(File("/sys/fs/cgroup/apps"), File("/sys/fs/cgroup"))

    fun cgroupFreezePaths(uid: Int) = defaultRoots.map { "${it.invariantSeparatorsPath}/uid_$uid/cgroup.freeze" }

    fun cgroupFreezeFiles(uid: Int, roots: List<File> = defaultRoots): List<File> = buildList {
        for (root in roots) {
            val uidDir = File(root, "uid_$uid")
            add(File(uidDir, "cgroup.freeze"))
            // Screen-off freezes can affect only a PID while the UID flag stays clear.
            val pidDirs = runCatching {
                uidDir.listFiles { child -> child.name.startsWith("pid_") && child.isDirectory }
            }.getOrNull()
            for (pidDir in pidDirs.orEmpty()) add(File(pidDir, "cgroup.freeze"))
        }
    }

    fun isFrozenText(raw: String?) = raw?.trim() == "1"

    private fun frozen(file: File) = runCatching { isFrozenText(file.readText()) }.getOrDefault(false)

    private fun greezeManager(): Any? {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            .invoke(null, "greezer") ?: return null
        return Class.forName("miui.greeze.IGreezeManager\$Stub")
            .getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)
    }

    private fun isUidFrozenByGreezer(uid: Int): Boolean = runCatching {
        val manager = greezeManager() ?: return@runCatching false
        Class.forName("miui.greeze.IGreezeManager").getMethod("isUidFrozen", Integer.TYPE)
            .invoke(manager, uid) == true
    }.getOrDefault(false)

    private fun requestThaw(uid: Int) {
        val manager = greezeManager() ?: return
        val api = Class.forName("miui.greeze.IGreezeManager")
        val uids = IntArray::class.java
        val int = Integer.TYPE
        try {
            api.getMethod("thawUids", uids, int, String::class.java)
                .invoke(manager, intArrayOf(uid), 1000, "qqfarm_patrol")
        } catch (_: NoSuchMethodException) {
            api.getMethod("thawUids", uids, int).invoke(manager, intArrayOf(uid), 1000)
        }
    }

    fun thawIfFrozen(uid: Int) {
        if (uid < 10000) return
        val files = cgroupFreezeFiles(uid)
        if (files.any(::frozen) || isUidFrozenByGreezer(uid)) {
            runCatching { requestThaw(uid) }
            for (file in files) if (frozen(file)) runCatching { file.writeText("0") }
        }
    }
}

internal object DisplayTasks {
    private val header = Regex("""^Display\s+#(\d+)\b""")
    private val task = Regex("""\bTask\{[^}]*?\s#(\d+)\b""")

    private fun section(dump: String, display: Int): Sequence<String> = sequence {
        var active = false
        for (raw in dump.lineSequence()) {
            val line = raw.trimStart()
            val id = header.find(line)?.groupValues?.get(1)
            if (id != null) active = id.toIntOrNull() == display
            else if (active) {
                if (line.startsWith("RootWindowContainer") || line.startsWith("Resumed activities") ||
                    line.startsWith("Activities waiting") || line.startsWith("mCurrentUser")) break
                yield(line)
            }
        }
    }

    fun onMain(dump: String) = section(dump, 0).any {
        it.startsWith("topResumedActivity") && "com.tencent.mobileqq/" in it && "GameActivity" in it &&
            ("1112386029" in it || "com.tencent.mobileqq/.minigame" in it)
    }

    fun ids(dump: String, display: Int): Set<Int> {
        if (display <= 0) return emptySet()
        return section(dump, display).filter {
            it.startsWith("* Task{") || it.startsWith("Task{") || it.startsWith("* RootTask{")
        }.mapNotNull { task.find(it)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { id -> id > 0 } }.toSet()
    }
}

/** Standalone app_process entry point. No application or hook runtime is required. */
object HeadlessDisplayHelper {
    internal const val VIRTUAL_DISPLAY_NAME = "qqfarm_bg"
    @Volatile private var patrolEnded = false

    private fun report(message: String) {
        println(message)
        System.out.flush()
    }

    private fun activities() = HyperOsWindowHelper.command("dumpsys", "activity", "activities")

    private fun mainMetrics(manager: DisplayManager): Triple<Int, Int, Int> {
        val metrics = android.util.DisplayMetrics()
        runCatching {
            @Suppress("DEPRECATION")
            manager.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.getRealMetrics(metrics)
        }
        val w = metrics.widthPixels.takeIf { it in 320..4096 } ?: 720
        val h = metrics.heightPixels.takeIf { it in 480..4096 } ?: 1280
        val dpi = metrics.densityDpi.takeIf { it in 120..960 } ?: 320
        return Triple(w, h, dpi)
    }

    private fun create(manager: DisplayManager, reader: ImageReader, w: Int, h: Int, dpi: Int): VirtualDisplay {
        val basic = 1 or 8
        val group = basic or 1024 or 2048
        val touch = group or 64 or 256
        for (flags in intArrayOf(touch or 4096 or 16384 or 65536, touch, group, basic)) {
            try {
                manager.createVirtualDisplay(VIRTUAL_DISPLAY_NAME, w, h, dpi, reader.surface, flags)?.let { return it }
            } catch (_: SecurityException) {
                continue
            } catch (_: IllegalArgumentException) {
                continue
            }
        }
        error("Virtual display unavailable")
    }

    private fun removeTasks(display: Int, entered: Int) {
        // A reported task may have moved to the main screen. Never trust its ID alone.
        val dump = activities()
        val owned = DisplayTasks.ids(dump, display)
        val service = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)
        val remove = Class.forName("android.app.IActivityTaskManager").getMethod("removeTask", Int::class.java)
        for (id in owned.sortedByDescending { it == entered }) {
            runCatching { remove.invoke(service, id) }
        }
    }

    private fun terminate(): Unit = exitProcess(0)

    @JvmStatic
    @Suppress("DEPRECATION")
    fun main(args: Array<String>) {
        val timeout = args.getOrNull(0)?.toLongOrNull()?.coerceIn(1, 180) ?: 115L
        val url = args.getOrNull(1).orEmpty()
        val hostUid = args.getOrNull(2)?.toIntOrNull()?.takeIf { it >= 10000 } ?: -1
        var watcher: Thread? = null
        var display: VirtualDisplay? = null
        var reader: ImageReader? = null
        var worker: HandlerThread? = null
        var task = -1
        val commands = java.util.concurrent.ArrayBlockingQueue<String>(1)
        thread(isDaemon = true) {
            Thread.sleep(timeout * 1000)
            commands.offer("CANCEL")
            Thread.sleep(5000)
            exitProcess(1)
        }
        try {
            require(FreeformRules.safe(url))
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
            val type = Class.forName("android.app.ActivityThread")
            val system = type.getMethod("systemMain").invoke(null)
            val context = type.getMethod("getSystemContext").invoke(system) as Context
            if (DisplayTasks.onMain(activities())) {
                report("ALREADY_ON_MAIN")
                return
            }
            val dm = context.getSystemService(DisplayManager::class.java)
            val (w, h, dpi) = mainMetrics(dm)
            worker = HandlerThread("farm-frames").apply { start() }
            reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            reader.setOnImageAvailableListener({ source ->
                runCatching { source.acquireLatestImage()?.close() }
            }, Handler(worker.looper))
            display = create(dm, reader, w, h, dpi)
            val id = display.display.displayId
            check(id > 0)
            report("VD_READY $id")
            val output = HyperOsWindowHelper.command("am", "start", "--display", id.toString(), "-a",
                "android.intent.action.VIEW", "-d", url, "-p", "com.tencent.mobileqq")
            check(!output.contains("Error", ignoreCase = true))
            report("LAUNCHED")
            if (hostUid >= 10000) watcher = thread(name = "farm-host-thaw", isDaemon = true) {
                val fastUntil = android.os.SystemClock.elapsedRealtime() + 4000L
                while (!patrolEnded) {
                    HostFreezeGuard.thawIfFrozen(hostUid)
                    try {
                        Thread.sleep(if (android.os.SystemClock.elapsedRealtime() < fastUntil) 250L else 800L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
            thread(isDaemon = true) {
                try {
                    val input = System.`in`.bufferedReader()
                    while (true) {
                        val line = input.readLine()?.trim() ?: break
                        if (line == "CANCEL" || line.startsWith("EXIT ")) {
                            commands.offer(line)
                            break
                        }
                    }
                } finally {
                    commands.offer("CANCEL")
                }
            }
            task = commands.take().removePrefix("EXIT ").toIntOrNull() ?: -1
        } catch (_: Throwable) {
            report("LAUNCH_FAILED")
        } finally {
            patrolEnded = true
            watcher?.interrupt()
            display?.let { vd ->
                runCatching { removeTasks(vd.display.displayId, task) }
                runCatching { vd.release() }
            }
            runCatching { reader?.close() }
            worker?.quitSafely()
            HostFreezeGuard.thawIfFrozen(hostUid)
            report("VD_CLOSED")
            terminate()
        }
    }
}
