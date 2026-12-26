package io.github.deaanchora.qqfarm

import android.content.Context
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import org.json.JSONObject
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 通过 MAIN ScriptRuntime.evaluateJs(String) 调用 globalThis.__qqFarmAuto，
 * 并接收原生事件或带前缀的日志上报。
 */
object ScriptBridge {

    @Volatile
    private var mainRuntime: Any? = null

    @Volatile
    private var injected = false

    @Volatile
    private var injectAttempts = 0

    @Volatile
    private var appContext: Context? = null

    /**
     * V8 上下文就绪门控。
     *
     * 真机崩溃根因（Bugly tombstone 已证实）：
     *  ScriptRuntime.<init> 在 ScriptSystem.onScriptEngineChange(...) 期间、于 JSThread 上执行，
     *  此时 C++ 侧 v8::Context 还是 nullptr。若在构造函数返回后立刻 evaluateJs，
     *  v8::ScriptCompiler::Compile(Local<Context> == 0x0) 直接 SIGSEGV (fault addr 0x0)。
     * 因此只有宿主真正开始执行 loadScript / 自己调用 evaluateJs 之后，才允许置 true。
     */
    @Volatile
    private var v8Ready: Boolean = false

    /** 标记「当前求值是本模块自己发起的」，用于阻止 evaluateJs hook 重入。 */
    private val evaluatingOwn = ThreadLocal<Boolean>()

    private const val MAX_ATTEMPTS = 12
    private val bridgeConnectionLock = Any()

    @Volatile
    private var bridgeConnectedLogged = false

    // Standalone so it works even if the automation script failed to install.
    private val JS_EMIT_EXPR = """
        (function(payload){
            var g = globalThis, tt = g.__TT__GLOBAL__, text = JSON.stringify(payload);
            var cores = [g.QQJSCore, g.window && g.window.QQJSCore, tt && tt.QQJSCore, g.WeixinJSCore];
            for (var i = 0; i < cores.length; i++) {
                try {
                    var core = cores[i];
                    if (core && typeof core.invokeHandler === 'function') {
                        var ret = core.invokeHandler('${C.BRIDGE_EVENT}', text, 0);
                        if (typeof ret === 'string' && ret.indexOf('"ok":true') >= 0) return;
                    }
                } catch (_) {}
            }
            var line = '${C.BRIDGE_TAG}' + text;
            var roots = [g.__ttObjdec__, g, tt && tt.__ttObjdec__];
            for (var j = 0; j < roots.length; j++) {
                try {
                    var triton = roots[j] && roots[j].Triton;
                    var script = triton && triton.Script;
                    if (script && typeof script._log === 'function') { script._log(line); return; }
                } catch (_) {}
            }
            try { if (g.console && typeof g.console.error === 'function') g.console.error(line); } catch (_) {}
        })
    """.trimIndent()

    /** evaluateJs hook 内判定：本次调用是否由本模块发起（防止自触发死循环）。 */
    fun isEvaluatingOwnJs(): Boolean = evaluatingOwn.get() == true

    fun attachContext(context: Context?) {
        if (context != null) appContext = context
    }

    fun appContextOrNull(): Context? = appContext

    /**
     * 仅记录 MAIN ScriptRuntime，绝不在此触发注入：
     * 此方法由 ScriptRuntime.<init> 的 afterHookedMethod 调用，此刻 V8 上下文尚未创建。
     */
    @Synchronized
    fun setMainRuntime(runtime: Any?) {
        if (runtime == null) return
        if (mainRuntime === runtime) {
            if (!BridgeState.scriptRuntimeCaptured) {
                BridgeState.scriptRuntimeCaptured = true
                BridgeState.notifyChanged()
            }
            return
        }
        if (mainRuntime != null) resetSchedule()
        mainRuntime = runtime
        injected = false
        injectAttempts = 0
        v8Ready = false
        BridgeState.scriptRuntimeCaptured = true
        BridgeState.notifyChanged()
        XposedBridge.log(
            "[${C.TAG}] 已捕获 MAIN ScriptRuntime: ${runtime.javaClass.name}（等待 V8 上下文就绪后再注入，本次不触发求值）"
        )
    }

    /** 宿主侧确认 V8 上下文已就绪（loadScript 已跑过 / 宿主自己 evaluateJs 过）。 */
    @Synchronized
    fun markV8Ready(runtime: Any?) {
        if (runtime != null && mainRuntime !== runtime) {
            setMainRuntime(runtime)
        }
        if (!v8Ready) {
            v8Ready = true
            XposedBridge.log("[${C.TAG}] V8 上下文已就绪，允许注入与求值")
        }
    }

    fun isV8Ready(): Boolean = v8Ready

    fun hasRuntime(): Boolean = mainRuntime != null

    @Synchronized
    fun tryInject(reason: String) {
        // 未收到 V8 就绪信号前严禁注入：否则会在 v8::Context==0x0 时编译脚本导致 SIGSEGV
        if (!v8Ready) return
        if (mainRuntime == null) return
        // 只在确认当前小程序就是《QQ经典农场》(appId=1112386029) 时注入，避免影响其它小程序
        if (!GameHooks.farmActive) return
        if (injected) return
        if (injectAttempts >= MAX_ATTEMPTS) return
        injectAttempts++
        val js = ModuleAssets.loadJs(appContext)
        if (js == null) {
            val message = "内置脚本读取失败：${ModuleAssets.lastError}"
            LogBus.add("error", message)
            XposedBridge.log("[${C.TAG}] $message ($reason, attempt=$injectAttempts)")
            return
        }
        val wrapped = buildString {
            append("try{\n")
            append("try{globalThis.__qqFarmHeadlessMute=${HeadlessAudioMute.shouldMute()};}catch(_){}\n")
            append(js)
            append("\n}catch(e){try{")
            append(JS_EMIT_EXPR)
            append("({type:'log',level:'error',msg:'脚本注入异常:'+String(e&&e.message?e.message:e)});")
            append("}catch(_){}}")
        }
        val ok = evaluate(wrapped)
        if (ok) {
            injected = true
            LogBus.add("info", "已向 MAIN 脚本引擎注入自动化核心（$reason）")
            // 立即推送当前配置
            pushConfig(ConfigStore.resolveForGame(appContext))
            pushHeadlessMute(HeadlessAudioMute.shouldMute())
        } else {
            XposedBridge.log("[${C.TAG}] evaluateJs 调用失败，稍后重试 ($reason, attempt=$injectAttempts)")
        }
    }

    fun pushHeadlessMute(muted: Boolean) {
        if (!v8Ready || mainRuntime == null || !injected) return
        evaluate("try{globalThis.__qqFarmHeadlessMute=$muted;globalThis.__qqFarmAuto.setHeadlessMute($muted);}catch(_){}")
    }

    fun isInjected(): Boolean = injected

    fun evaluate(js: String): Boolean {
        if (!v8Ready) {
            XposedBridge.log("[${C.TAG}] V8 上下文尚未就绪，跳过本次 evaluateJs（避免原生崩溃）")
            return false
        }
        val rt = mainRuntime ?: return false
        if (!nativeHandleAlive(rt)) return false
        evaluatingOwn.set(true)
        return try {
            try {
                XposedHelpers.callMethod(rt, "evaluateJs", js)
            } finally {
                evaluatingOwn.set(false)
            }
            true
        } catch (t: Throwable) {
            XposedBridge.log("[${C.TAG}] evaluateJs 异常: ${t.message}")
            false
        }
    }

    /**
     * 反射校验 ScriptRuntime.long nativeHandle：为 0 说明 C++ 侧 ScriptRuntime 尚未附着，
     * 此时求值同样会 SIGSEGV。字段不存在时（宿主版本差异）放行。
     */
    private fun nativeHandleAlive(rt: Any): Boolean {
        try {
            var c: Class<*>? = rt.javaClass
            while (c != null && c != Any::class.java) {
                for (f in c.declaredFields) {
                    if (f.name != "nativeHandle") continue
                    f.isAccessible = true
                    val v = f.get(rt)
                    if (v is Long && v == 0L) {
                        XposedBridge.log("[${C.TAG}] ScriptRuntime.nativeHandle==0，跳过本次 evaluateJs（避免原生崩溃）")
                        return false
                    }
                    return true
                }
                c = c.superclass
            }
        } catch (t: Throwable) {
            XposedBridge.log("[${C.TAG}] 读取 nativeHandle 失败，放行: ${t.message}")
        }
        return true
    }

    fun pushConfig(cfg: FarmConfig) {
        if (mainRuntime == null) return
        val json = cfg.toJsJson()
        if (!evaluate(
                "(function(){try{var A=globalThis.__qqFarmAuto;if(A&&A.updateConfig){A.updateConfig($json);}else{" +
                    "$JS_EMIT_EXPR({type:'log',level:'warn',msg:'等待自动化核心就绪'});}}catch(e){}})()"
            )) {
            injected = false
        }
    }

    fun requestRunOnce(reason: String = "overlay"): Boolean = evaluate(
        "(function(){try{var A=globalThis.__qqFarmAuto;if(A){A.runOnce(${JSONObject.quote(reason)});}else{" +
            "$JS_EMIT_EXPR({type:'log',level:'warn',msg:'自动化核心尚未就绪，请退出重进农场'});}}catch(e){}})()"
    )

    fun requestStart(): Boolean = evaluate(
        "(function(){try{var A=globalThis.__qqFarmAuto;if(A&&A.startLoop){A.startLoop();}}catch(e){}})()"
    )

    fun requestStop(): Boolean = evaluate(
        "(function(){try{var A=globalThis.__qqFarmAuto;if(A&&A.stopLoop){A.stopLoop();}}catch(e){}})()"
    )

    fun requestDiag(): Boolean = evaluate(
        "(function(){try{var A=globalThis.__qqFarmAuto;if(A&&A.pushDiag){A.pushDiag();}else if(A&&A.updateConfig){A.updateConfig({});}}catch(e){}})()"
    )

    fun requestPing(): Boolean = evaluate(
        "(function(){try{var A=globalThis.__qqFarmAuto;" +
            "$JS_EMIT_EXPR({type:'ping',v:A?A.version:'none'});}catch(e){}})()"
    )

    fun teardown() {
        mainRuntime = null
        injected = false
        injectAttempts = 0
        v8Ready = false
        synchronized(bridgeConnectionLock) { bridgeConnectedLogged = false }
        BridgeState.scriptRuntimeCaptured = false
        BridgeState.jsReady = false
        resetSchedule()
        BridgeState.notifyChanged()
    }

    private fun resetSchedule() {
        HarvestNotifyBridge.resetCycle()
        BridgeState.running = false
        BridgeState.busy = false
        BridgeState.tripped = false
        BridgeState.gameConnected = false
        BridgeState.nextRunAt = 0L
        BridgeState.nextRunReason = ""
        BridgeState.nextHarvestAt = 0L
        BridgeState.nextHarvestReason = ""
        BridgeState.farmNextAt = 0L
        BridgeState.ranchNextAt = 0L
        SmartScheduler.cancel(appContext)
        // The module app owns the reminder; it must survive runtime teardown.
    }

    private fun syncSchedule(o: JSONObject) {
        BridgeState.nextRunReason = o.optString("nextRunReason")
        BridgeState.nextHarvestAt = o.optLong("nextHarvestAt")
        BridgeState.nextHarvestReason = o.optString("nextHarvestReason")
        BridgeState.farmNextAt = o.optLong("farmNextAt")
        BridgeState.ranchNextAt = o.optLong("ranchNextAt")
        BridgeState.nextRunAt = o.optLong("nextRunAt")
        SmartScheduler.sync(appContext, BridgeState.running, BridgeState.nextRunAt, BridgeState.nextRunReason)

        val cfg = ConfigStore.resolveForGame(appContext)
        // Startup packets have no harvest observation yet; they must not clear a persisted alarm.
        val harvestScheduleKnown = o.optBoolean("harvestScheduleKnown", BridgeState.nextHarvestAt > 0L)
        if ((cfg.notifyOnHarvest && harvestScheduleKnown) ||
            (!cfg.notifyOnHarvest && HarvestNotifyBridge.hasEnabledPlan())
        ) {
            HarvestNotifyBridge.sync(
                appContext, cfg.notifyOnHarvest, BridgeState.nextHarvestAt, BridgeState.nextHarvestReason,
                BridgeState.farmNextAt, BridgeState.ranchNextAt
            )
        }
        val completion = HarvestNotifyBridge.progress(appContext, BridgeState.busy, harvestScheduleKnown,
            o.optString("summary", o.optString("lastSummary")), BridgeState.nextHarvestAt,
            BridgeState.nextHarvestReason, cfg)
        if (cfg.cloudNotifyEnabled && harvestScheduleKnown) {
            CloudNotifyClient.sync(
                true, cfg.cloudNotifyUrl, cfg.cloudNotifyToken,
                BridgeState.nextHarvestAt, BridgeState.nextHarvestReason,
                BridgeState.farmNextAt, BridgeState.ranchNextAt, completion
            )
        } else if (!cfg.cloudNotifyEnabled) {
            CloudNotifyClient.cancelEnabledPlan()
        }
    }

    // ------------------------------------------------------------------
    // JS -> Java 上报解析
    // ------------------------------------------------------------------

    /** 原生事件通道传来的原始 JSON（ScriptRuntime.onScriptCall 的 data 参数）。 */
    fun onBridgeJson(text: String, channel: String = "onScriptCall") {
        val t = text.trim()
        if (t.isEmpty()) return
        if (t[0] == '{') {
            try {
                handlePayload(JSONObject(t), channel)
            } catch (x: Throwable) {
            }
            return
        }
        onBridgeLine(t, channel)
    }

    fun onBridgeLine(line: String, channel: String = "log") {
        val idx = line.indexOf(C.BRIDGE_TAG)
        if (idx < 0) return
        val json = line.substring(idx + C.BRIDGE_TAG.length).trim()
        if (json.isEmpty() || json[0] != '{') return
        try {
            handlePayload(JSONObject(json), channel)
        } catch (t: Throwable) {
            // 非法 JSON：忽略（绝不因此影响宿主）
        }
    }

    private val activityReports by lazy {
        ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(4),
            ThreadPoolExecutor.DiscardOldestPolicy()).apply { allowCoreThreadTimeOut(true) }
    }

    @android.webkit.JavascriptInterface
    fun reportActivities(json: String) {
        val context = appContext ?: return
        if (!ActivityMonitor.isValidReportPayload(json)) return
        val app = context.applicationContext ?: context
        activityReports.execute {
            val deliveredByProvider = try {
                val extras = android.os.Bundle().apply {
                    putString(ActivityMonitor.EXTRA_ACTIVITIES_JSON, json)
                }
                app.contentResolver.call(BridgeProvider.URI, "activity_report", null, extras) != null
            } catch (_: RuntimeException) {
                false
            }
            if (deliveredByProvider) return@execute
            if (HarvestNotifyBridge.sendActivityReportLoopback(json)) return@execute
            try {
                val intent = android.content.Intent(ActivityMonitor.ACTION_REPORT_ACTIVITIES)
                    .setComponent(
                        android.content.ComponentName(C.MODULE_PKG, "${C.MODULE_PKG}.HarvestAlarmReceiver")
                    )
                    .addFlags(
                        android.content.Intent.FLAG_INCLUDE_STOPPED_PACKAGES or
                            android.content.Intent.FLAG_RECEIVER_FOREGROUND
                    )
                    .putExtra(ActivityMonitor.EXTRA_ACTIVITIES_JSON, json)
                if (android.os.Build.VERSION.SDK_INT >= 34) {
                    val options = android.app.BroadcastOptions.makeBasic()
                        .setShareIdentityEnabled(true)
                        .toBundle()
                    app.sendBroadcast(intent, null, options)
                } else {
                    app.sendBroadcast(intent)
                }
            } catch (_: RuntimeException) {
                LogBus.add("warn", "Activity report unavailable")
            }
        }
    }

    private fun handlePayload(o: JSONObject, channel: String) {
        val type = o.optString("type")
        if (type.isEmpty()) return
        if (!bridgeConnectedLogged) {
            synchronized(bridgeConnectionLock) {
                if (!bridgeConnectedLogged) {
                    bridgeConnectedLogged = true
                    XposedBridge.log("[${C.TAG}] JS->Java 通道已打通 (channel=$channel, type=$type)")
                }
            }
        }
        when (type) {
            "activity_report" -> reportActivities(o.optString("activities_json"))
            "log" -> {
                val lvl = o.optString("level", "info")
                val msg = o.optString("msg", "")
                if (msg.isNotEmpty()) {
                    // Status packets omit the breaker flag; mirror its existing transition log.
                    if (mainRuntime != null && lvl == "warn" && msg.endsWith("已自动暂停巡检（熔断保护）")) {
                        BridgeState.tripped = true
                    }
                    LogBus.add(lvl, msg)
                    if (lvl == "error") {
                        BridgeState.notifyChanged()
                    }
                }
            }

            "status" -> {
                if (mainRuntime == null) return
                BridgeState.jsReady = true
                BridgeState.running = o.optBoolean("running", false)
                BridgeState.busy = o.optBoolean("busy", false)
                if (o.optInt("consecutiveErrors", -1) == 0) BridgeState.tripped = false
                if (o.optBoolean("harvestScheduleKnown")) BridgeState.gameConnected = true
                syncSchedule(o)
                val sm = o.optString("summary", "")
                if (sm.isNotEmpty()) BridgeState.lastSummary = sm
                BridgeState.notifyChanged()
            }

            "summary" -> {
                BridgeState.lastSummary = o.optString("text", "")
                HarvestNotifyBridge.summary(BridgeState.lastSummary)
                BridgeState.notifyChanged()
            }

            "diag" -> {
                if (mainRuntime == null) return
                BridgeState.jsReady = true
                val d = o.optJSONObject("diag") ?: o
                BridgeState.lastDiagJson = d.toString()
                BridgeState.netControl = d.optBoolean("netControl", false)
                BridgeState.netControlSource = d.optString("netControlSource", "")
                BridgeState.systemCaptured = d.optBoolean("systemCaptured", false)
                BridgeState.moduleCount = d.optInt("moduleCount", 0)
                val pb = d.optJSONObject("pb")
                BridgeState.pbReady = pb != null && (pb.optBoolean("gamepb", false) || pb.optBoolean("mygamepb", false))
                val mc = d.optJSONObject("mcboot")
                BridgeState.mcbootReady = mc != null &&
                    (mc.optBoolean("animal", false) || mc.optBoolean("homestead", false) || mc.optBoolean("index", false))
                BridgeState.running = d.optBoolean("running", BridgeState.running)
                BridgeState.busy = d.optBoolean("busy", BridgeState.busy)
                BridgeState.tripped = d.optBoolean("tripped", BridgeState.tripped)
                if (d.has("netReady")) BridgeState.gameConnected = d.optBoolean("netReady")
                syncSchedule(d)
                val sm = d.optString("lastSummary", "")
                if (sm.isNotEmpty()) BridgeState.lastSummary = sm
                BridgeState.notifyChanged()
            }

            "capture" -> {
                val what = o.optString("what", "")
                val src = o.optString("source", o.optString("host", ""))
                if (what.isNotEmpty()) LogBus.add("info", "协议抓钩：$what ${if (src.isNotEmpty()) "($src)" else ""}")
                if (what == "NetControl") {
                    BridgeState.netControl = true
                    BridgeState.netControlSource = src
                }
                BridgeState.notifyChanged()
            }

            "boot" -> {
                BridgeState.jsReady = true
                LogBus.add("info", "自动化核心已就绪 v${o.optString("version", "?")}")
                BridgeState.notifyChanged()
                // 同步回调可能发生在注入求值中；tryInject 返回后会推送配置。
                if (!isEvaluatingOwnJs()) pushConfig(ConfigStore.resolveForGame(appContext))
            }

            "ping" -> {
                BridgeState.jsReady = true
                BridgeState.notifyChanged()
            }
        }
    }
}
