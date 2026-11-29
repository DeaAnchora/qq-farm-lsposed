package io.github.deaanchora.qqfarm

import android.content.Context
import de.robv.android.xposed.XposedBridge
import java.io.File
import java.util.zip.ZipFile

/**
 * 从**模块自身 APK** 读取 assets/qqfarm_bot.js。
 *
 * 关键点：宿主 `context.assets` 指向的是 QQ 的资源，绝不能用来读模块资源。
 * 因此：① 优先用 IXposedHookZygoteInit 拿到的 startupParam.modulePath 直接解 zip；
 *      ② 退路：模块类所在的 ClassLoader 资源流；
 *      ③ 退路：PackageManager 查询模块包 sourceDir。
 */
object ModuleAssets {

    private const val ENTRY_ZIP = "assets/qqfarm_bot.js"
    private const val ENTRY_ZIP_ALT = "qqfarm_bot.js"

    @Volatile
    private var cached: String? = null

    @Volatile
    var lastError: String = ""
        private set

    fun loadJs(context: Context? = null): String? {
        cached?.let { return it }

        // ① modulePath（Zygote/CopyOnWrite 注入时给出的模块 APK 绝对路径）
        val path = XposedEntry.modulePath
        if (!path.isNullOrEmpty()) {
            try {
                if (File(path).isFile) {
                    ZipFile(path).use { zip ->
                        val entry = zip.getEntry(ENTRY_ZIP) ?: zip.getEntry(ENTRY_ZIP_ALT)
                        if (entry != null) {
                            val text = zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readText() }
                            if (text.length > 1024) {
                                cached = text
                                XposedBridge.log("[${C.TAG}] 已从 modulePath 读取 JS (${text.length} 字节): $path")
                                return text
                            }
                        } else {
                            lastError = "模块 APK 内缺少 $ENTRY_ZIP"
                        }
                    }
                } else {
                    lastError = "modulePath 不是文件: $path"
                }
            } catch (t: Throwable) {
                lastError = "读取 modulePath 失败: ${t.message}"
                XposedBridge.log("[${C.TAG}] $lastError")
            }
        } else {
            lastError = "modulePath 为空（IXposedHookZygoteInit 未生效）"
        }

        // ② 类加载器资源（模块 dex 由 LSPosed 从模块 APK 载入，资源流同样指向模块 APK）
        try {
            val cl = XposedEntry::class.java.classLoader ?: ModuleAssets::class.java.classLoader
            val stream = cl?.getResourceAsStream(ENTRY_ZIP)
            if (stream != null) {
                val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                if (text.length > 1024) {
                    cached = text
                    XposedBridge.log("[${C.TAG}] 已从 ClassLoader 读取 JS (${text.length} 字节)")
                    return text
                }
            }
        } catch (t: Throwable) {
            XposedBridge.log("[${C.TAG}] ClassLoader 读取 JS 失败: ${t.message}")
        }

        // ③ PackageManager 查模块包路径
        if (context != null) {
            try {
                val info = context.packageManager.getApplicationInfo(C.MODULE_PKG, 0)
                val src = info.sourceDir
                if (src != null) {
                    ZipFile(src).use { zip ->
                        val entry = zip.getEntry(ENTRY_ZIP)
                        if (entry != null) {
                            val text = zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readText() }
                            if (text.length > 1024) {
                                cached = text
                                XposedBridge.log("[${C.TAG}] 已从 PackageManager 读取 JS (${text.length} 字节)")
                                return text
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                XposedBridge.log("[${C.TAG}] PackageManager 读取 JS 失败: ${t.message}")
            }
        }

        XposedBridge.log("[${C.TAG}] 无法加载 qqfarm_bot.js: $lastError")
        return null
    }
}
