package io.github.deaanchora.qqfarm

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.IXposedHookZygoteInit
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * LSPosed 模块入口。
 *
 * 进程过滤：packageName == "com.tencent.mobileqq" 且 processName 包含 ":mini"。
 * 模块资源读取：必须使用 startupParam.modulePath（宿主 context.assets 指向 QQ 自己）。
 */
class XposedEntry : IXposedHookZygoteInit, IXposedHookLoadPackage {

    companion object {
        @Volatile
        var modulePath: String? = null
            private set
    }

    override fun initZygote(startupParam: IXposedHookZygoteInit.StartupParam) {
        try {
            modulePath = startupParam.modulePath
            XposedBridge.log("[${C.TAG}] initZygote, modulePath=$modulePath")
        } catch (t: Throwable) {
            XposedBridge.log("[${C.TAG}] initZygote 异常: ${t.message}")
        }
        try {
            ConfigStore.initXPrefs()
        } catch (t: Throwable) {
            XposedBridge.log("[${C.TAG}] 初始化 XSharedPreferences 失败: ${t.message}")
        }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != C.QQ_PKG) return
        val processName = lpparam.processName ?: ""
        if (!processName.contains(C.MINI_PROCESS_MARK)) return

        XposedBridge.log("[${C.TAG}] 已进入 QQ 小程序进程: $processName")
        try {
            ConfigStore.initXPrefs()
            GameHooks.install(lpparam)
        } catch (t: Throwable) {
            XposedBridge.log("[${C.TAG}] GameHooks 安装失败: $t")
        }
    }
}
