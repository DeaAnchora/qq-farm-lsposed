package io.github.deaanchora.qqfarm

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.reflect.Method
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * QQ :mini 进程内的全部 Hook 安装与生命周期编排。
 *
 * 依赖的真机签名（QQ 9.3.75 / versionCode 16580，均已从 tinker_classN.apk DEX 核实）：
 *  - com.tencent.qqmini.minigame.GameRuntime
 *      loadMiniApp(MiniAppInfo) / onLoadMiniAppInfo(MiniAppInfo,Z,String)
 *      onGameLaunched(TritonEngine,GameLaunchStatistic) / onFirstFrame(FirstFrameStatistic)
 *      onRuntimeAttachActivity(Activity,ViewGroup) / onRuntimeDestroy()
 *      getMiniAppInfo() -> MiniAppInfo(appId)
 *  - com.tencent.mobileqq.triton.internal.script.ScriptRuntime
 *      field type: ScriptContextType(MAIN/OPEN_DATA/WORKER)
 *      evaluateJs(String) / loadScript(ScriptFile) / loadScript(String,String,String,String)
 *      onScriptCall(String,String,int,int) -> String
 *
 * 关键修复（真机实测）：QQ 9.3.75 的 :mini3/:mini4 进程在 handleLoadPackage 之后、
 * Application.attachBaseContext 阶段用 Tinker 加载 /data/data/com.tencent.mobileqq/tinker/.../tinker_classN.apk
 * 并替换 ClassLoader。因此只挂在 lpparam.classLoader 上的 Hook 对真正运行的 TinkerClassLoader 完全无效。
 * 现在改为「多 ClassLoader 追踪」：handleLoadPackage + Application.onCreate + Instrumentation.newActivity
 * + BaseDexClassLoader 构造 + 游戏 Activity 生命周期，任一路径拿到新 ClassLoader 都会补挂一次。
 */
object GameHooks {

    @Volatile
    var farmActive: Boolean = false
        private set

    @Volatile
    private var activity: Activity? = null

    internal fun isCurrentActivity(act: Activity) = activity === act

    @Volatile
    private var overlay: GameOverlayController? = null

    /** overlay 当前挂载的 Activity（用于跨 Activity 重新挂载）。 */
    @Volatile
    private var overlayActivity: Activity? = null

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var logDelegateHooked = false

    @Volatile
    private var preloadFinished = false

    /** 已扫描过的 ClassLoader（Tinker / BaseDexClassLoader 会不断产生新的）。 */
    private val seenLoaders: MutableSet<ClassLoader> =
        Collections.newSetFromMap(ConcurrentHashMap<ClassLoader, Boolean>())

    /** 已成功挂钩的类，避免重复 hook 造成回调重复。 */
    private val hookedClasses: MutableSet<Class<*>> =
        Collections.newSetFromMap(ConcurrentHashMap<Class<*>, Boolean>())

    /** 框架层（Instrumentation / BaseDexClassLoader / Activity 生命周期）监听只安装一次。 */
    @Volatile
    private var frameworkHooked = false

    @Volatile
    private var mainCapturedLogged = false

    // ------------------------------------------------------------------
    // 0. 安装入口
    // ------------------------------------------------------------------
    fun install(lpparam: XC_LoadPackage.LoadPackageParam) {
        val cl = lpparam.classLoader
        XposedBridge.log(
            "[${C.TAG}] GameHooks.install 开始, cl=${cl.javaClass.name}, id=${System.identityHashCode(cl)}"
        )
        // 1) 先按 handleLoadPackage 给的 ClassLoader 尝试（老版本 / 未走 Tinker 的情况）
        installForClassLoader(cl, "handleLoadPackage")
        // 2) 再装一次性的框架层监听：Tinker 替换 ClassLoader 之后会被这些回调再次触发安装
        installFrameworkListeners()
        LogBus.add("info", "已挂钩 QQ :mini 进程，等待启动《QQ经典农场》…")
        BridgeState.notifyChanged()
    }

    /**
     * 对同一个 ClassLoader 只扫描一次；跳过宿主 BootClassLoader 和模块自身 ClassLoader。
     */
    private fun installForClassLoader(cl: ClassLoader?, source: String) {
        if (cl == null) return
        if (cl === GameHooks::class.java.classLoader) return
        val clName = try {
            cl.javaClass.name
        } catch (t: Throwable) {
            ""
        }
        if (clName.contains("BootClassLoader")) return
        if (!seenLoaders.add(cl)) return
        XposedBridge.log(
            "[${C.TAG}] 扫描 ClassLoader: $clName (from=$source, id=${System.identityHashCode(cl)})"
        )
        hookGameRuntime(cl, source)
        hookScriptRuntime(cl, source)
        hookVConsoleLog(cl, source)
        hookTritonDiagnostics(cl)
    }

    // ------------------------------------------------------------------
    // 0.1 框架层 ClassLoader / 生命周期监听（只安装一次）
    // ------------------------------------------------------------------
    @Synchronized
    private fun installFrameworkListeners() {
        if (frameworkHooked) return
        frameworkHooked = true
        HeadlessAudioMute.installHooks()

        // a) Application.onCreate 之前：Tinker 已完成 ClassLoader 替换
        try {
            XposedBridge.hookAllMethods(
                Instrumentation::class.java,
                "callApplicationOnCreate",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        try {
                            val app = param.args?.getOrNull(0) as? Application ?: return
                            installForClassLoader(app.classLoader, "AppOnCreate")
                            installForClassLoader(app.javaClass.classLoader, "AppOnCreate")
                            installForClassLoader(app.baseContext?.classLoader, "AppOnCreate")
                            ScriptBridge.attachContext(app.applicationContext)
                        } catch (t: Throwable) {
                            XposedBridge.log("[${C.TAG}] callApplicationOnCreate hook 异常: $t")
                        }
                    }
                })
            XposedBridge.log("[${C.TAG}] 已安装框架监听 Instrumentation.callApplicationOnCreate")
        } catch (t: Throwable) {
            XposedBridge.log("[${C.TAG}] hook callApplicationOnCreate 失败: $t")
        }

        // a2) 兜底：Application.attachBaseContext（Tinker 加载补丁 dex 的位置），此时 ClassLoader 可能已替换
        try {
            XposedBridge.hookAllMethods(
                Application::class.java,
                "attachBaseContext",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            val app = param.thisObject as? Application ?: return
                            installForClassLoader(app.classLoader, "AppAttachBaseContext")
                            installForClassLoader(app.javaClass.classLoader, "AppAttachBaseContext")
                        } catch (t: Throwable) {
                            XposedBridge.log("[${C.TAG}] attachBaseContext hook 异常: $t")
                        }
                    }
                })
        } catch (t: Throwable) {
            XposedBridge.log("[${C.TAG}] hook attachBaseContext 失败: $t")
        }

        // b) Instrumentation.newActivity(ClassLoader, String, Intent)
        try {
            XposedBridge.hookAllMethods(
                Instrumentation::class.java,
                "newActivity",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        try {
                            val args = param.args ?: return
                            val className = args.getOrNull(1) as? String ?: ""
                            val cl = args.getOrNull(0) as? ClassLoader
                            installForClassLoader(cl, "newActivity:$className")
                            val intent = args.getOrNull(2) as? Intent
                            if (!farmActive && inspectIntentForFarm(intent)) {
                                activateFarm("newActivityIntent:$className")
                            }
                        } catch (t: Throwable) {
                            XposedBridge.log("[${C.TAG}] newActivity hook 异常: $t")
                        }
                    }
                })
            XposedBridge.log("[${C.TAG}] 已安装框架监听 Instrumentation.newActivity")
        } catch (t: Throwable) {
            XposedBridge.log("[${C.TAG}] hook newActivity 失败: $t")
        }

        // c) dalvik.system.BaseDexClassLoader 所有构造函数（Tinker / 插件化 dex 新 ClassLoader 的来源）
        try {
            val bdcl = try {
                Class.forName("dalvik.system.BaseDexClassLoader")
            } catch (t: Throwable) {
                null
            }
            if (bdcl != null) {
                XposedBridge.hookAllConstructors(bdcl, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            val cl = param.thisObject as? ClassLoader ?: return
                            if (cl === GameHooks::class.java.classLoader) return
                            val cn = cl.javaClass.name
                            if (cn.contains("BootClassLoader")) return
                            installForClassLoader(cl, "BaseDexCL:${cl.javaClass.simpleName}")
                        } catch (t: Throwable) {
                        }
                    }
                })
                XposedBridge.log("[${C.TAG}] 已安装框架监听 BaseDexClassLoader 构造函数")
            } else {
                XposedBridge.log("[${C.TAG}] 未找到 dalvik.system.BaseDexClassLoader")
            }
        } catch (t: Throwable) {
            XposedBridge.log("[${C.TAG}] hook BaseDexClassLoader 失败: $t")
        }

        // d) + e) Activity 生命周期
        hookActivityLifecycle()
    }

    private fun hookActivityLifecycle() {
        try {
            XposedBridge.hookAllMethods(
                Activity::class.java,
                "onCreate",
                activityShowHook("ActivityOnCreate")
            )
        } catch (t: Throwable) {
            XposedBridge.log("[${C.TAG}] hook Activity.onCreate 失败: $t")
        }
        try {
            XposedBridge.hookAllMethods(
                Activity::class.java,
                "onResume",
                activityShowHook("ActivityOnResume")
            )
        } catch (t: Throwable) {
            XposedBridge.log("[${C.TAG}] hook Activity.onResume 失败: $t")
        }
        try {
            XposedBridge.hookAllMethods(
                Activity::class.java,
                "onDestroy",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            val act = param.thisObject as? Activity ?: return
                            if (act !== activity) return
                            HeadlessAudioMute.clear()
                            activity = null
                            hideOverlay()
                            LogBus.add("info", "游戏 Activity 已销毁：${act.javaClass.simpleName}")
                        } catch (t: Throwable) {
                            XposedBridge.log("[${C.TAG}] Activity.onDestroy hook 异常: $t")
                        }
                    }
                })
        } catch (t: Throwable) {
            XposedBridge.log("[${C.TAG}] hook Activity.onDestroy 失败: $t")
        }
        XposedBridge.log("[${C.TAG}] 已安装框架监听 Activity onCreate/onResume/onDestroy")
    }

    private fun activityShowHook(label: String): XC_MethodHook = object : XC_MethodHook() {
        override fun afterHookedMethod(param: MethodHookParam) {
            try {
                val act = param.thisObject as? Activity ?: return
                if (!isGameActivityLike(act)) return
                handleGameActivity(act, "$label:${act.javaClass.simpleName}")
                if (label == "ActivityOnResume" && farmActive) {
                    HarvestNotifyBridge.entered(act)
                    SmartScheduler.checkDueOnResume()
                }
            } catch (t: Throwable) {
                XposedBridge.log("[${C.TAG}] $label hook 异常: $t")
            }
        }
    }

    /** 只关心承载小游戏 / 农场的 Activity：GameActivity*、*Mini*、*qqmini*。 */
    private fun isGameActivityLike(act: Activity): Boolean {
        val n = try {
            act.javaClass.name
        } catch (t: Throwable) {
            return false
        }
        return n.contains("GameActivity") ||
            n.contains("Mini", ignoreCase = true) ||
            n.contains("qqmini", ignoreCase = true)
    }

    @Suppress("DEPRECATION")
    internal fun displayId(act: Activity): Int? = if (android.os.Build.VERSION.SDK_INT >= 30)
        act.display?.displayId else act.windowManager.defaultDisplay?.displayId

    @Suppress("DEPRECATION")
    internal fun displayName(act: Activity): String? = runCatching {
        if (android.os.Build.VERSION.SDK_INT >= 30) act.display?.name
        else act.windowManager.defaultDisplay?.name
    }.getOrNull()

    private fun isVirtualDisplay(act: Activity) = displayId(act)?.let { it != android.view.Display.DEFAULT_DISPLAY } == true

    private fun handleGameActivity(act: Activity, source: String) {
        try {
            HeadlessAudioMute.updateForActivity(act)
            installForClassLoader(act.javaClass.classLoader, source)
            installForClassLoader(act.classLoader, source)
            activity = act
            ScriptBridge.attachContext(act.applicationContext)
            if (!farmActive && inspectIntentForFarm(safeIntent(act))) {
                activateFarm("ActivityIntent:${act.javaClass.simpleName}")
            }
            if (farmActive) {
                // 关键：Activity 已就绪就立刻挂悬浮球，不依赖 onRuntimeAttachActivity 的时序
                showOverlay(act, null)
            }
        } catch (t: Throwable) {
            XposedBridge.log("[${C.TAG}] $source 处理异常: $t")
        }
    }

    private fun safeIntent(act: Activity): Intent? = try {
        act.intent
    } catch (t: Throwable) {
        null
    }

    // ------------------------------------------------------------------
    // 1. GameRuntime：AppID 检测 + 生命周期
    // ------------------------------------------------------------------
    private fun hookGameRuntime(cl: ClassLoader, source: String) {
        val cls = findClassOrNull(C.CLS_GAME_RUNTIME, cl)
        if (cls == null) {
            // Tinker 会稍后加载，不是版本不匹配，不要报 error 吓人
            if (source == "handleLoadPackage") {
                LogBus.add(
                    "info",
                    "handleLoadPackage 阶段暂未找到 ${C.CLS_GAME_RUNTIME}，Tinker 加载后会自动补挂"
                )
            }
            return
        }
        if (!hookedClasses.add(cls)) return

        hookNamed(cls, "loadMiniApp", "loadMiniApp", source)
        hookNamed(cls, "onLoadMiniAppInfo", "onLoadMiniAppInfo", source)
        hookNamed(cls, "onGameLaunched", "onGameLaunched", source)
        hookNamed(cls, "onFirstFrame", "onFirstFrame", source)
        hookNamed(cls, "onRuntimeDestroy", "onRuntimeDestroy", source)

        // onRuntimeAttachActivity(Activity, ViewGroup)
        try {
            XposedBridge.hookAllMethods(cls, "onRuntimeAttachActivity", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val args = param.args ?: return
                        val act = args.getOrNull(0) as? Activity ?: return
                        val container = args.getOrNull(1) as? ViewGroup
                        ScriptBridge.attachContext(act.applicationContext)
                        activity = act
                        HeadlessAudioMute.updateForActivity(act)
                        refreshFarmState(param.thisObject, "onRuntimeAttachActivity")
                        if (farmActive) {
                            HarvestNotifyBridge.entered(act)
                            showOverlay(act, container)
                        }
                    } catch (t: Throwable) {
                        XposedBridge.log("[${C.TAG}] onRuntimeAttachActivity hook 异常: $t")
                    }
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("[${C.TAG}] hook onRuntimeAttachActivity 失败(from=$source): $t")
        }

        XposedBridge.log(
            "[${C.TAG}] 成功挂钩 ${cls.name} (from=$source, cl=${cl.javaClass.name}, id=${System.identityHashCode(cls)})"
        )
    }

    private fun hookNamed(cls: Class<*>, methodName: String, label: String, source: String) {
        try {
            XposedBridge.hookAllMethods(cls, methodName, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        when (label) {
                            "onRuntimeDestroy" -> handleRuntimeDestroy()
                            else -> refreshFarmState(param.thisObject, label)
                        }
                    } catch (t: Throwable) {
                        XposedBridge.log("[${C.TAG}] $methodName hook 异常: $t")
                    }
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("[${C.TAG}] hook $methodName 失败(from=$source): $t")
        }
    }

    private fun refreshFarmState(runtime: Any?, reason: String) {
        if (runtime == null) return
        val appId = readAppId(runtime)
        if (appId.isEmpty()) return
        XposedBridge.log("[${C.TAG}] GameRuntime.$reason -> appId=$appId")
        if (appId == C.FARM_APPID) {
            activateFarm("GameRuntime.$reason")
        } else if (farmActive) {
            farmActive = false
            BridgeState.farmRuntimeActive = false
            handleRuntimeDestroy()
        }
    }

    /**
     * 统一激活入口：无论从 appId / 脚本路径 / Intent 哪条路识别到农场，
     * 都在这里切换状态、挂悬浮球并注入脚本。
     */
    private fun activateFarm(reason: String) {
        if (!farmActive) {
            farmActive = true
            activity?.let { HeadlessAudioMute.updateForActivity(it) }
            BridgeState.farmRuntimeActive = true
            LogBus.add("info", "检测到《QQ经典农场》(appId=${C.FARM_APPID}, $reason)")
            BridgeState.notifyChanged()
        }
        val act = activity
        if (act != null) {
            HarvestNotifyBridge.entered(act)
            showOverlay(act, null)
        }
        if (preloadFinished && !ScriptBridge.isInjected()) {
            ScriptBridge.tryInject(reason)
        }
    }

    private fun readAppId(runtime: Any): String {
        // getMiniAppInfo() -> MiniAppInfo，其父类 MiniAppBaseInfo 上字段 appId: String
        val info = try {
            XposedHelpers.callMethod(runtime, "getMiniAppInfo")
        } catch (t: Throwable) {
            null
        } ?: run {
            try {
                XposedHelpers.getObjectField(runtime, "miniAppInfo")
            } catch (t: Throwable) {
                null
            }
        }
        if (info == null) return ""
        // 字段 appId
        try {
            val v = XposedHelpers.getObjectField(info, "appId")
            if (v is String && v.isNotEmpty()) return v
        } catch (t: Throwable) {
        }
        // getter getAppId()
        try {
            val v = XposedHelpers.callMethod(info, "getAppId")
            if (v is String && v.isNotEmpty()) return v
        } catch (t: Throwable) {
        }
        // 遍历类层次上的字段（优先名字含 app 的字符串字段）
        try {
            var c: Class<*>? = info.javaClass
            while (c != null && c != Any::class.java) {
                for (f in c.declaredFields) {
                    val isAppField = f.name.lowercase().contains("app")
                    if (!isAppField) continue
                    f.isAccessible = true
                    val v = f.get(info)
                    if (v is String && v.matches(Regex("\\d{6,20}"))) return v
                }
                c = c.superclass
            }
        } catch (t: Throwable) {
        }
        return ""
    }

    private fun handleRuntimeDestroy() {
        HeadlessAudioMute.clear()
        preloadFinished = false
        farmActive = false
        BridgeState.farmRuntimeActive = false
        hideOverlay()
        ScriptBridge.teardown()
        LogBus.add("info", "游戏运行时已销毁，自动化已停止")
        BridgeState.notifyChanged()
    }

    // ------------------------------------------------------------------
    // 1.1 Intent 识别：从启动参数里找 appId=1112386029
    // ------------------------------------------------------------------
    @Suppress("DEPRECATION")
    private fun inspectIntentForFarm(intent: Intent?): Boolean {
        if (intent == null) return false
        val extras = try {
            intent.extras
        } catch (t: Throwable) {
            null
        } ?: return false
        val keys = try {
            extras.keySet()
        } catch (t: Throwable) {
            null
        } ?: return false
        for (k in keys.toList()) {
            try {
                if (looksLikeFarmExtra(extras.get(k))) return true
            } catch (t: Throwable) {
                // Parcelable 反序列化异常：忽略该键
            }
        }
        return false
    }

    private fun looksLikeFarmExtra(value: Any?): Boolean {
        if (value == null) return false
        if (value is String) return value.contains(C.FARM_APPID)
        // 对象上是否存在 appId 字段且等于农场 appId
        try {
            var c: Class<*>? = value.javaClass
            while (c != null && c != Any::class.java) {
                for (f in c.declaredFields) {
                    if (!f.name.equals("appId", ignoreCase = true)) continue
                    try {
                        f.isAccessible = true
                        val v = f.get(value)?.toString() ?: continue
                        if (v.contains(C.FARM_APPID)) return true
                    } catch (t: Throwable) {
                    }
                }
                c = c.superclass
            }
        } catch (t: Throwable) {
        }
        return try {
            value.toString().contains(C.FARM_APPID)
        } catch (t: Throwable) {
            false
        }
    }

    // ------------------------------------------------------------------
    // 2. ScriptRuntime：MAIN 上下文捕获 + JS 注入 + JS->Java 事件
    // ------------------------------------------------------------------
    private fun hookScriptRuntime(cl: ClassLoader, source: String) {
        val cls = findClassOrNull(C.CLS_SCRIPT_RUNTIME, cl)
        if (cls == null) {
            if (source == "handleLoadPackage") {
                LogBus.add(
                    "info",
                    "handleLoadPackage 阶段暂未找到 ${C.CLS_SCRIPT_RUNTIME}，等待 Tinker 加载后补挂"
                )
            }
            return
        }
        if (!hookedClasses.add(cls)) return

        try {
            XposedBridge.hookAllConstructors(cls, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val runtime = param.thisObject ?: return
                        if (!isMainContext(runtime)) return
                        if (!mainCapturedLogged) {
                            mainCapturedLogged = true
                            XposedBridge.log(
                                "[${C.TAG}] 首次捕获 MAIN ScriptRuntime (from=$source, cl=${runtime.javaClass.classLoader?.javaClass?.name})"
                            )
                        }
                        BridgeState.scriptRuntimeCaptured = true
                        ScriptBridge.setMainRuntime(runtime)
                        hookLogDelegateOf(runtime)
                    } catch (t: Throwable) {
                        XposedBridge.log("[${C.TAG}] ScriptRuntime 构造 hook 异常: $t")
                    }
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("[${C.TAG}] hook ScriptRuntime 构造失败(from=$source): $t")
        }

        // evaluateJs(String) —— 宿主自己成功求值即证明 V8 上下文已就绪
        try {
            XposedBridge.hookAllMethods(cls, "evaluateJs", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        // 本模块自己发起的求值不参与判定，避免重入 tryInject
                        if (ScriptBridge.isEvaluatingOwnJs()) return
                        val runtime = param.thisObject ?: return
                        if (!isMainContext(runtime)) return
                        ScriptBridge.markV8Ready(runtime)
                        if (preloadFinished && farmActive && !ScriptBridge.isInjected()) {
                            ScriptBridge.tryInject("evaluateJs-after")
                        }
                    } catch (t: Throwable) {
                    }
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("[${C.TAG}] hook evaluateJs 失败: $t")
        }

        // loadScript(ScriptFile) / loadScript(String,String,String,String)
        // 关键：在 game.js 执行前(before)先注入 System.register 包装器，确保零遗漏捕获 Oops / NetControl / mygamepb
        try {
            XposedBridge.hookAllMethods(cls, "loadScript", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    try {
                        val runtime = param.thisObject ?: return
                        if (!isMainContext(runtime)) return
                        val name = guessScriptName(param.args)
                        XposedBridge.log(
                            "[${C.TAG}] loadScript-before: $name (farmActive=$farmActive, injected=${ScriptBridge.isInjected()})"
                        )
                        if (name.contains("6A3BB7D3D4349E2050E7B701AAD51600", ignoreCase = true)) {
                            // 通过脚本路径识别农场；activateFarm 仍受预加载门控。
                            activateFarm("loadScript-before:$name")
                        }
                        // game.js 前的兜底：此时宿主预加载已完成。
                        if (isGameEntryScript(name) && farmActive && !ScriptBridge.isInjected()) {
                            // 已进入脚本编译阶段，V8 上下文此时必定已建好
                            ScriptBridge.markV8Ready(runtime)
                            ScriptBridge.tryInject("loadScript-before:$name")
                        }
                    } catch (t: Throwable) {
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val runtime = param.thisObject ?: return
                        if (!isMainContext(runtime)) return
                        val name = guessScriptName(param.args)
                        XposedBridge.log("[${C.TAG}] loadScript-after: $name")
                        if (param.hasThrowable()) return
                        // V8 readiness alone does not mean the host JS globals have been installed.
                        ScriptBridge.markV8Ready(runtime)
                        if (name.substringAfterLast('/').substringAfterLast('\\').equals("QGameAndroid.js", ignoreCase = true)) {
                            preloadFinished = true
                        }
                        if (preloadFinished && farmActive && !ScriptBridge.isInjected()) {
                            ScriptBridge.tryInject("loadScript-after:$name")
                        }
                    } catch (t: Throwable) {
                    }
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("[${C.TAG}] hook loadScript 失败: $t")
        }

        // onScriptCall(String,String,int,int) -> String：JS -> Java 自定义事件
        try {
            XposedBridge.hookAllMethods(cls, "onScriptCall", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    try {
                        val args = param.args ?: return
                        val event = args.getOrNull(0) as? String ?: return
                        if (event != C.BRIDGE_EVENT) return
                        val data = args.getOrNull(1) as? String
                        if (!data.isNullOrEmpty()) ScriptBridge.onBridgeJson(data, "onScriptCall")
                        // 仅在返回 String 的重载上回写结果，避免破坏其它签名
                        val rt = (param.method as? Method)?.returnType
                        if (rt == String::class.java) {
                            param.result = "{\"ok\":true}"
                        }
                    } catch (t: Throwable) {
                    }
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("[${C.TAG}] hook onScriptCall 失败: $t")
        }

        XposedBridge.log(
            "[${C.TAG}] 成功挂钩 ${cls.name} (from=$source, cl=${cl.javaClass.name}, id=${System.identityHashCode(cls)})"
        )
    }

    private fun guessScriptName(args: Array<Any?>?): String {
        if (args == null) return ""
        for (a in args) {
            try {
                when (a) {
                    null -> {}
                    is String -> if (a.endsWith(".js")) return a
                    else -> {
                        val n = XposedHelpers.callMethod(a, "getName") as? String
                        if (!n.isNullOrEmpty()) return n
                        val p = XposedHelpers.callMethod(a, "getPath") as? String
                        if (!p.isNullOrEmpty()) return p
                    }
                }
            } catch (t: Throwable) {
            }
        }
        return ""
    }

    /**
     * 判定是否为「真正的游戏入口脚本」。
     *
     * 只有取文件名最后一段恰好等于 game.js 才算入口：
     *  - 排除基础库入口 WAGame.js / QQGame.js / QGame.js（大小写差异已由精确匹配排除，此处再显式挡一层）
     *  - 排除 subpackages/ 分包脚本
     * 这样既能抢在 game.js 执行前注入 System.register 拦截器，又不会在基础库阶段误判。
     */
    private fun isGameEntryScript(name: String): Boolean {
        if (name.isEmpty()) return false
        val lower = name.lowercase()
        if (lower.contains("subpackages")) return false
        val file = lower.substringAfterLast('/').substringAfterLast('\\')
        if (file != "game.js") return false
        return file != "wagame.js" && file != "qqgame.js" && file != "qgame.js"
    }

    /** 判定 ScriptRuntime 是否 MAIN 上下文（type 字段为 ScriptContextType 枚举）。 */
    private fun isMainContext(runtime: Any): Boolean {
        try {
            val v = XposedHelpers.getObjectField(runtime, "type")
            if (v != null) {
                val name = if (v is Enum<*>) v.name else v.toString()
                return name.contains("MAIN", ignoreCase = true)
            }
        } catch (t: Throwable) {
        }
        // 兜底：遍历字段找 ScriptContextType
        try {
            var c: Class<*>? = runtime.javaClass
            while (c != null && c != Any::class.java) {
                for (f in c.declaredFields) {
                    val tn = f.type.name
                    if (tn.contains("ScriptContextType")) {
                        f.isAccessible = true
                        val v = f.get(runtime) ?: continue
                        val name = if (v is Enum<*>) v.name else v.toString()
                        return name.contains("MAIN", ignoreCase = true)
                    }
                }
                c = c.superclass
            }
        } catch (t: Throwable) {
        }
        return false
    }

    // ------------------------------------------------------------------
    // 3. 日志桥：LogDelegate / VConsoleView / TTLog + TTChannel 异常
    // ------------------------------------------------------------------
    private fun hookTritonDiagnostics(cl: ClassLoader) {
        findClassOrNull("com.tencent.mobileqq.triton.engine.TTLog", cl)?.let { cls ->
            if (hookedClasses.add(cls)) hookStringLogMethods("TTLog", cls)
        }
        val cls = findClassOrNull("com.tencent.mobileqq.triton.api.TTChannel", cl) ?: return
        if (!hookedClasses.add(cls)) return
        try {
            XposedBridge.hookAllMethods(cls, "handleJavaScriptException", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val args = param.args ?: return
                    for (arg in args) {
                        val text = when (arg) {
                            is String -> arg
                            is ByteArray -> arg.toString(Charsets.UTF_8)
                            else -> continue
                        }
                        XposedBridge.log("[${C.TAG}][JS_ERR] ${text.take(400)}")
                    }
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("[${C.TAG}] hook TTChannel.handleJavaScriptException 失败: $t")
        }
    }

    private fun hookVConsoleLog(cl: ClassLoader, source: String) {
        val cls = findClassOrNull(C.CLS_VCONSOLE, cl) ?: return
        if (!hookedClasses.add(cls)) return
        val ok = hookStringLogMethods("VConsoleView", cls)
        if (ok) {
            XposedBridge.log(
                "[${C.TAG}] 成功挂钩 ${cls.name} (from=$source, cl=${cl.javaClass.name}, id=${System.identityHashCode(cls)})"
            )
        }
    }

    /** 从 ScriptRuntime 实例反射拿到 EngineContext/EngineData 的 LogDelegate 实现类并挂钩。 */
    private fun hookLogDelegateOf(runtime: Any) {
        if (logDelegateHooked) return
        try {
            val delegate = findLogDelegate(runtime) ?: return
            logDelegateHooked = hookStringLogMethods("LogDelegate", delegate.javaClass)
            if (logDelegateHooked) {
                LogBus.add("info", "已挂钩 JS 日志桥：${delegate.javaClass.name}")
            }
        } catch (t: Throwable) {
            XposedBridge.log("[${C.TAG}] 挂钩 LogDelegate 失败: $t")
        }
    }

    private fun findLogDelegate(runtime: Any): Any? {
        // 1) EngineContext.getEngineData().getLogDelegate()
        val holders = ArrayList<Any>()
        try {
            var c: Class<*>? = runtime.javaClass
            while (c != null && c != Any::class.java) {
                for (f in c.declaredFields) {
                    val tn = f.type.name
                    if (tn.contains("EngineContext") || tn.contains("EngineData")) {
                        try {
                            f.isAccessible = true
                            f.get(runtime)?.let { holders.add(it) }
                        } catch (t: Throwable) {
                        }
                    }
                }
                c = c.superclass
            }
        } catch (t: Throwable) {
        }
        for (h in holders) {
            val data = callSafely(h, "getEngineData") ?: h
            val delegate = callSafely(data, "getLogDelegate")
            if (delegate != null) return delegate
        }
        // 2) 直接在当前类里找 LogDelegate 字段
        try {
            var c: Class<*>? = runtime.javaClass
            while (c != null && c != Any::class.java) {
                for (f in c.declaredFields) {
                    if (f.type.name.contains("LogDelegate")) {
                        f.isAccessible = true
                        f.get(runtime)?.let { return it }
                    }
                }
                c = c.superclass
            }
        } catch (t: Throwable) {
        }
        return null
    }

    private fun callSafely(target: Any, method: String): Any? = try {
        XposedHelpers.callMethod(target, method)
    } catch (t: Throwable) {
        null
    }

    /** 挂钩目标类上所有含 String 参数且名字像日志的方法。 */
    private fun hookStringLogMethods(label: String, cls: Class<*>): Boolean {
        val hooked = mutableListOf<String>()
        try {
            val methods: Array<Method> = collectMethods(cls)
            for (m in methods) {
                val params = m.parameterTypes
                if (!params.any { it == String::class.java }) continue
                val n = m.name.lowercase()
                if (!(n.contains("log") || n.contains("print") || n.contains("console"))) continue
                try {
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val args = param.args ?: return
                            for (arg in args) {
                                if (arg is String && arg.contains(C.BRIDGE_TAG)) {
                                    ScriptBridge.onBridgeLine(arg, "log:$label")
                                }
                            }
                        }
                    })
                    hooked.add(params.joinToString(",", "${m.name}(", ")") { it.simpleName })
                } catch (t: Throwable) {
                }
            }
        } catch (t: Throwable) {
            XposedBridge.log("[${C.TAG}] $label 方法枚举失败: $t")
        }
        if (hooked.isNotEmpty()) {
            XposedBridge.log("[${C.TAG}] $label ${cls.name} 已挂钩: ${hooked.joinToString()}")
        }
        return hooked.isNotEmpty()
    }

    private fun collectMethods(cls: Class<*>): Array<Method> {
        val all = ArrayList<Method>()
        var c: Class<*>? = cls
        while (c != null && c != Any::class.java) {
            try {
                all.addAll(c.declaredMethods)
            } catch (t: Throwable) {
            }
            c = c.superclass
        }
        return all.toTypedArray()
    }

    private fun findClassOrNull(name: String, cl: ClassLoader): Class<*>? = try {
        XposedHelpers.findClassIfExists(name, cl)
    } catch (t: Throwable) {
        null
    }

    // ------------------------------------------------------------------
    // 4. 悬浮层
    // ------------------------------------------------------------------
    private fun showOverlay(act: Activity, container: ViewGroup?) {
        if (isVirtualDisplay(act)) return
        main.post {
            try {
                if (act.isFinishing || isDestroyedSafe(act)) return@post
                val existing = overlay
                if (existing != null && existing.isAttached() && overlayActivity === act) {
                    existing.refresh()
                    return@post
                }
                if (existing != null) {
                    try {
                        existing.detach()
                    } catch (t: Throwable) {
                    }
                    overlay = null
                    overlayActivity = null
                }
                val controller = GameOverlayController(act)
                controller.attach(container)
                if (controller.isAttached()) {
                    overlay = controller
                    overlayActivity = act
                } else {
                    LogBus.add("warn", "悬浮球挂载未完成（${act.javaClass.simpleName}），稍后将重试")
                }
            } catch (t: Throwable) {
                XposedBridge.log("[${C.TAG}] 悬浮层创建失败: $t")
                LogBus.add("error", "悬浮层创建失败：${t.message}")
            }
        }
    }

    private fun isDestroyedSafe(act: Activity): Boolean = try {
        act.isDestroyed
    } catch (t: Throwable) {
        false
    }

    private fun hideOverlay() {
        main.post {
            try {
                overlay?.detach()
            } catch (t: Throwable) {
            }
            overlay = null
            overlayActivity = null
        }
    }

    // ------------------------------------------------------------------
    // 5. 供悬浮面板使用
    // ------------------------------------------------------------------
    fun currentContext(): android.content.Context? = activity ?: ScriptBridge.appContextOrNull()

    fun currentConfig(): FarmConfig = ConfigStore.resolveForGame(currentContext())

    fun saveAndPush(cfg: FarmConfig) {
        ConfigStore.saveOverlay(currentContext(), cfg)
        ScriptBridge.pushConfig(cfg)
    }
}
