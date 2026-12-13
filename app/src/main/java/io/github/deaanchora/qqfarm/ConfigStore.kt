package io.github.deaanchora.qqfarm

import android.content.Context
import android.content.SharedPreferences
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge

/**
 * 配置读取/写入。
 * - QQ 进程内：优先 XSharedPreferences（依赖 LSPosed 的 xposedsharedprefs=true），失败回退默认值。
 * - 模块 App 内：普通 SharedPreferences（尽力创建 MODE_WORLD_READABLE，Android 7+ 会抛异常，故 try/catch 回退）。
 */
object ConfigStore {

    @Volatile
    private var xprefs: XSharedPreferences? = null

    fun initXPrefs() {
        if (xprefs != null) return
        try {
            xprefs = XSharedPreferences(C.MODULE_PKG, C.PREFS_NAME)
        } catch (t: Throwable) {
            XposedBridge.log("[${C.TAG}] XSharedPreferences 初始化失败: ${t.message}")
        }
    }

    /** 读取模块 App 侧配置（QQ 进程内调用）。 */
    fun readFromModule(): FarmConfig {
        val p = xprefs ?: run {
            initXPrefs()
            xprefs
        }
        return try {
            p?.reload()
            if (p != null && p.file != null) FarmConfig.fromPrefs(p) else FarmConfig()
        } catch (t: Throwable) {
            XposedBridge.log("[${C.TAG}] 读取模块配置失败: ${t.message}")
            FarmConfig()
        }
    }

    /** 模块 App 是否已激活过（能被 QQ 进程读到非空配置即认为可用）。 */
    fun isModulePrefsAvailable(): Boolean = try {
        val p = xprefs ?: run { initXPrefs(); xprefs }
        p?.reload()
        p?.file != null
    } catch (t: Throwable) {
        false
    }

    // ---------- 模块 App 自身 ----------

    fun openPrefs(context: Context): SharedPreferences {
        // 兼容老式 Xposed：尽量给出 world-readable；Android 7+ 会抛 SecurityException，回退私有模式。
        return try {
            @Suppress("DEPRECATION")
            context.getSharedPreferences(C.PREFS_NAME, Context.MODE_WORLD_READABLE)
        } catch (t: Throwable) {
            context.getSharedPreferences(C.PREFS_NAME, Context.MODE_PRIVATE)
        }
    }

    fun saveFromApp(context: Context, cfg: FarmConfig) {
        val edit = openPrefs(context).edit()
        cfg.writeTo(edit)
        edit.commit()
    }

    fun loadInApp(context: Context): FarmConfig = FarmConfig.fromPrefs(openPrefs(context))

    fun saveExcludeFromRecents(context: Context, exclude: Boolean) {
        openPrefs(context).edit().putBoolean(FarmConfig.K.EXCLUDE_FROM_RECENTS, exclude).apply()
    }

    // ---------- QQ 进程内（悬浮面板） ----------

    fun openOverlayPrefs(context: Context): SharedPreferences =
        context.getSharedPreferences(C.OVERLAY_PREFS, Context.MODE_PRIVATE)

    /** QQ 进程内的面板覆盖配置（仅影响本机游戏会话，落盘在 QQ 数据目录）。 */
    fun readOverlay(context: Context?, base: FarmConfig): FarmConfig {
        if (context == null) return base
        return try {
            val p = openOverlayPrefs(context)
            if (!p.contains(FarmConfig.K.ENABLED)) base else FarmConfig.fromPrefs(p).copy(
                // Older overlays don't contain these keys; honor the module's settings until saved in-game.
                smartSchedule = p.getBoolean(FarmConfig.K.SMART_SCHEDULE, base.smartSchedule),
                // The module switch is the master permission to wake the reminder receiver.
                notifyOnHarvest = base.notifyOnHarvest && p.getBoolean(FarmConfig.K.NOTIFY_ON_HARVEST, true),
                freeformOnClick = base.freeformOnClick,
                freeformAutoLaunch = base.freeformAutoLaunch,
                freeformWindowStyle = base.freeformWindowStyle,
                freeformCorner = base.freeformCorner,
                freeformAutoClose = base.freeformAutoClose,
                freeformLockPolicy = base.freeformLockPolicy,
                freeformListenNotifications = base.freeformListenNotifications,
                freeformListenPackage = base.freeformListenPackage,
                cloudNotifyEnabled = base.cloudNotifyEnabled,
                cloudNotifyUrl = base.cloudNotifyUrl,
                cloudNotifyToken = base.cloudNotifyToken,
                excludeFromRecents = p.getBoolean(FarmConfig.K.EXCLUDE_FROM_RECENTS, base.excludeFromRecents),
                autoRefreshUi = p.getBoolean(FarmConfig.K.AUTO_REFRESH_UI, base.autoRefreshUi),
                ranchPlace = p.getBoolean(FarmConfig.K.RANCH_PLACE, base.ranchPlace),
                mallDailyFree = p.getBoolean(FarmConfig.K.MALL_DAILY_FREE, base.mallDailyFree),
                dailyShare = p.getBoolean(FarmConfig.K.DAILY_SHARE, base.dailyShare),
                mysteryShop = p.getBoolean(FarmConfig.K.MYSTERY_SHOP, base.mysteryShop)
            )
        } catch (t: Throwable) {
            base
        }
    }

    fun saveOverlay(context: Context?, cfg: FarmConfig) {
        if (context == null) return
        try {
            val edit = openOverlayPrefs(context).edit()
            cfg.writeTo(edit, includeCloud = false)
            edit.commit()
        } catch (t: Throwable) {
            XposedBridge.log("[${C.TAG}] 保存面板配置失败: ${t.message}")
        }
    }

    /** 完整解析：模块配置 + 游戏内面板覆盖。 */
    fun resolveForGame(context: Context?): FarmConfig {
        val module = readFromModule()
        return readOverlay(context, module)
    }
}
