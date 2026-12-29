package io.github.deaanchora.qqfarm

import android.content.Context
import io.github.deaanchora.qqfarm.FarmConfig.K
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
    fun readFromModule(): FarmConfig = moduleSnapshot().first

    private fun moduleSnapshot(): Pair<FarmConfig, Long> {
        val p = xprefs ?: run {
            initXPrefs()
            xprefs
        }
        return try {
            p?.reload()
            if (p != null && p.file != null) {
                FarmConfig.fromPrefs(p) to p.getLong(K.CONFIG_UPDATED_AT, 0L)
            } else FarmConfig() to 0L
        } catch (t: Throwable) {
            XposedBridge.log("[${C.TAG}] 读取模块配置失败: ${t.message}")
            FarmConfig() to 0L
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
        edit.putLong(K.CONFIG_UPDATED_AT, System.currentTimeMillis())
        edit.commit()
    }

    fun loadInApp(context: Context): FarmConfig = FarmConfig.fromPrefs(openPrefs(context))

    // These app-only choices must not invalidate newer overlay switches.
    fun saveHiddenSettings(context: Context, unlocked: Boolean? = null, monitor: Boolean? = null) {
        val edit = openPrefs(context).edit()
        if (unlocked != null) edit.putBoolean(K.HIDDEN_MENU, unlocked)
        if (monitor != null) edit.putBoolean(K.ACTIVITY_MONITOR, monitor)
        edit.apply()
    }

    fun saveExcludeFromRecents(context: Context, exclude: Boolean) {
        openPrefs(context).edit().putBoolean(FarmConfig.K.EXCLUDE_FROM_RECENTS, exclude).apply()
    }

    data class PatrolIpc(val port: Int, val secret: String, val display: Int, val session: Long)

    private const val KEY_PATROL_PORT = "patrol_ipc_port"
    private const val KEY_PATROL_SECRET = "patrol_ipc_secret"
    private const val KEY_PATROL_DISPLAY = "patrol_ipc_display"
    private const val KEY_PATROL_SESSION = "patrol_ipc_session"

    fun savePatrolIpc(context: Context, port: Int, secret: String, display: Int, session: Long) {
        openPrefs(context).edit()
            .putInt(KEY_PATROL_PORT, port)
            .putString(KEY_PATROL_SECRET, secret)
            .putInt(KEY_PATROL_DISPLAY, display)
            .putLong(KEY_PATROL_SESSION, session)
            .commit()
    }

    fun clearPatrolIpc(context: Context) {
        openPrefs(context).edit()
            .remove(KEY_PATROL_PORT)
            .remove(KEY_PATROL_SECRET)
            .remove(KEY_PATROL_DISPLAY)
            .remove(KEY_PATROL_SESSION)
            .commit()
    }

    fun readPatrolIpc(): PatrolIpc? {
        val p = xprefs ?: run { initXPrefs(); xprefs } ?: return null
        return try {
            p.reload()
            if (p.file == null) return null
            val port = p.getInt(KEY_PATROL_PORT, 0)
            val secret = p.getString(KEY_PATROL_SECRET, "").orEmpty()
            val display = p.getInt(KEY_PATROL_DISPLAY, -1)
            val session = p.getLong(KEY_PATROL_SESSION, 0L)
            if (port in 1..65535 && secret.isNotEmpty() && display > 0 && session > 0L) {
                PatrolIpc(port, secret, display, session)
            } else null
        } catch (_: Throwable) {
            null
        }
    }

    // ---------- QQ 进程内（悬浮面板） ----------

    fun openOverlayPrefs(context: Context): SharedPreferences =
        context.getSharedPreferences(C.OVERLAY_PREFS, Context.MODE_PRIVATE)

    fun saveOverlay(context: Context?, cfg: FarmConfig) {
        if (context == null) return
        try {
            val edit = openOverlayPrefs(context).edit().clear()
            OverlaySettings.switches(cfg).forEach { (key, value) -> edit.putBoolean(key, value) }
            edit.putLong(K.OVERLAY_UPDATED_AT, System.currentTimeMillis())
            edit.commit()
        } catch (t: Throwable) {
            XposedBridge.log("[${C.TAG}] 保存面板配置失败: ${t.message}")
        }
    }

    /** 完整解析：模块配置 + 游戏内面板覆盖。 */
    fun resolveForGame(context: Context?): FarmConfig {
        val (base, moduleUpdatedAt) = moduleSnapshot()
        if (context == null) return base
        return try {
            OverlaySettings.merge(base, moduleUpdatedAt, openOverlayPrefs(context).all)
        } catch (t: Throwable) {
            base
        }
    }
}

internal object OverlaySettings {
    fun switches(cfg: FarmConfig): Map<String, Boolean> = mapOf(
        K.ENABLED to cfg.enabled,
        K.SMART_SCHEDULE to cfg.smartSchedule,
        K.NOTIFY_ON_HARVEST to cfg.notifyOnHarvest,
        K.AUTO_REFRESH_UI to cfg.autoRefreshUi,
        K.HARVEST to cfg.harvest,
        K.REMOVE_DEAD to cfg.removeDead,
        K.CARE to cfg.care,
        K.PLANT to cfg.plant,
        K.FARM_TASK to cfg.farmDailyTask,
        K.FARM_PET_TRAVEL to cfg.farmPetTravel,
        K.RANCH_ENABLED to cfg.ranchEnabled,
        K.RANCH_HARVEST to cfg.ranchHarvest,
        K.RANCH_PLACE to cfg.ranchPlace,
        K.RANCH_FEED to cfg.ranchFeed,
        K.RANCH_CLEAN to cfg.ranchCleanStroke,
        K.RANCH_UPGRADE to cfg.ranchUpgrade,
        K.RANCH_TASK to cfg.ranchDailyTask,
        K.MALL_DAILY_FREE to cfg.mallDailyFree,
        K.DAILY_SHARE to cfg.dailyShare,
        K.MYSTERY_SHOP to cfg.mysteryShop,
        K.RARE_SHOP to cfg.rareShop,
        K.AUTO_ACTIVITY to cfg.autoActivity,
        K.CLAIM_MAIL to cfg.claimMail,
        K.FRIEND_STEAL to cfg.friendSteal
    )

    fun merge(base: FarmConfig, moduleUpdatedAt: Long, overlay: Map<String, *>): FarmConfig {
        val overlayUpdatedAt = overlay[K.OVERLAY_UPDATED_AT] as? Long ?: 0L
        if (overlay.isEmpty() || moduleUpdatedAt > overlayUpdatedAt) return base

        // Window launch policies are module-only, even for newer overlay snapshots.
        fun flag(key: String, fallback: Boolean) = overlay[key] as? Boolean ?: fallback
        return base.copy(
            enabled = flag(K.ENABLED, base.enabled),
            smartSchedule = flag(K.SMART_SCHEDULE, base.smartSchedule),
            notifyOnHarvest = base.notifyOnHarvest && flag(K.NOTIFY_ON_HARVEST, true),
            autoRefreshUi = flag(K.AUTO_REFRESH_UI, base.autoRefreshUi),
            harvest = flag(K.HARVEST, base.harvest),
            removeDead = flag(K.REMOVE_DEAD, base.removeDead),
            care = flag(K.CARE, base.care),
            plant = flag(K.PLANT, base.plant),
            farmDailyTask = flag(K.FARM_TASK, base.farmDailyTask),
            farmPetTravel = flag(K.FARM_PET_TRAVEL, base.farmPetTravel),
            ranchEnabled = flag(K.RANCH_ENABLED, base.ranchEnabled),
            ranchHarvest = flag(K.RANCH_HARVEST, base.ranchHarvest),
            ranchPlace = flag(K.RANCH_PLACE, base.ranchPlace),
            ranchFeed = flag(K.RANCH_FEED, base.ranchFeed),
            ranchCleanStroke = flag(K.RANCH_CLEAN, base.ranchCleanStroke),
            ranchUpgrade = flag(K.RANCH_UPGRADE, base.ranchUpgrade),
            ranchDailyTask = flag(K.RANCH_TASK, base.ranchDailyTask),
            mallDailyFree = flag(K.MALL_DAILY_FREE, base.mallDailyFree),
            dailyShare = flag(K.DAILY_SHARE, base.dailyShare),
            mysteryShop = flag(K.MYSTERY_SHOP, base.mysteryShop),
            rareShop = flag(K.RARE_SHOP, base.rareShop),
            autoActivity = flag(K.AUTO_ACTIVITY, base.autoActivity),
            claimMail = flag(K.CLAIM_MAIL, base.claimMail),
            friendSteal = flag(K.FRIEND_STEAL, base.friendSteal)
        )
    }
}
