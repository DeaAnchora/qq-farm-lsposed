package io.github.deaanchora.qqfarm

/** 全局常量：全部来自 analysis/QQ9375_HOOK_AND_SCHEMA.md 已核实的真机签名。 */
object C {
    const val MODULE_PKG = "io.github.deaanchora.qqfarm"
    const val PREFS_NAME = "qqfarm_prefs"
    const val OVERLAY_PREFS = "qqfarm_overlay_prefs"

    const val QQ_PKG = "com.tencent.mobileqq"
    const val MINI_PROCESS_MARK = ":mini"
    const val FARM_APPID = "1112386029"

    /** AppID 检测 / 生命周期 */
    const val CLS_GAME_RUNTIME = "com.tencent.qqmini.minigame.GameRuntime"
    const val CLS_MINI_APP_INFO = "com.tencent.qqmini.sdk.launcher.model.MiniAppInfo"
    const val CLS_TRITON_ENGINE = "com.tencent.mobileqq.triton.TritonEngine"
    const val CLS_GAME_LAUNCH_STAT = "com.tencent.mobileqq.triton.statistic.GameLaunchStatistic"
    const val CLS_FIRST_FRAME_STAT = "com.tencent.mobileqq.triton.statistic.FirstFrameStatistic"

    /** JS 运行时注入点 */
    const val CLS_SCRIPT_RUNTIME = "com.tencent.mobileqq.triton.internal.script.ScriptRuntime"
    const val CLS_SCRIPT_CONTEXT_TYPE = "com.tencent.mobileqq.triton.script.ScriptContextType"
    const val CLS_SCRIPT_FILE = "com.tencent.mobileqq.triton.script.ScriptFile"

    /** JS 日志备用桥接 */
    const val CLS_VCONSOLE = "com.tencent.qqmini.minigame.ui.VConsoleView"
    const val CLS_LOG_DELEGATE = "com.tencent.mobileqq.triton.utils.LogDelegate"

    const val ASSET_JS = "assets/qqfarm_bot.js"
    const val BRIDGE_TAG = "[QQFARM_BRIDGE]"
    const val BRIDGE_EVENT = "__qqfarm_bridge__"

    const val TAG = "QQFarm"
    const val MAX_LOG = 50
}
