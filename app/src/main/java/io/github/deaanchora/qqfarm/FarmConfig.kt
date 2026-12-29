package io.github.deaanchora.qqfarm

import android.content.SharedPreferences
import org.json.JSONObject

/**
 * 模块配置。既用于 MainActivity（写入 MODE_PRIVATE/WORLD_READABLE 的 SharedPreferences），
 * 也用于 QQ :mini 进程（通过 XSharedPreferences 读取 + 游戏内悬浮面板覆盖）。
 */
data class FarmConfig(
    // 总控
    var enabled: Boolean = true,
    var intervalMin: Int = 10,
    var smartSchedule: Boolean = true,
    var notifyOnHarvest: Boolean = true,
    var headlessOnClick: Boolean = false,
    var headlessOnAuto: Boolean = false,
    var freeformOnClick: Boolean = true,
    var freeformAutoLaunch: Boolean = false,
    var freeformWindowStyle: String = "mini",
    var freeformCorner: Int = 2,
    var freeformAutoClose: Boolean = true,
    var freeformLockPolicy: String = "defer_unlock",
    var freeformListenNotifications: Boolean = false,
    var freeformListenPackage: String = "",
    var cloudNotifyEnabled: Boolean = false,
    var cloudNotifyUrl: String = "",
    var cloudNotifyToken: String = "",
    val excludeFromRecents: Boolean = true,
    val autoRefreshUi: Boolean = true,
    var jitterPct: Int = 20,
    // 农场
    var harvest: Boolean = true,
    var removeDead: Boolean = true,
    var care: Boolean = true,
    var plant: Boolean = true,
    var sell: Boolean = false,
    var farmDailyTask: Boolean = true,
    var farmPetTravel: Boolean = true,
    var plantStrategy: String = "bag",
    var seedId: Long = 0L,
    // 牧场
    var ranchEnabled: Boolean = true,
    var ranchHarvest: Boolean = true,
    var ranchPlace: Boolean = true,
    var ranchFeed: Boolean = true,
    var ranchCleanStroke: Boolean = true,
    var ranchUpgrade: Boolean = true,
    var ranchDailyTask: Boolean = true,
    // 福利
    var mallDailyFree: Boolean = true,
    var dailyShare: Boolean = true,
    var mysteryShop: Boolean = true,
    var hiddenMenuUnlocked: Boolean = false,
    var activityMonitorEnabled: Boolean = false,
    var rareShop: Boolean = true,
    var autoActivity: Boolean = true,
    var claimMail: Boolean = true,
    var friendSteal: Boolean = false,
    // 风控
    var delayMin: Int = 800,
    var delayMax: Int = 1800,
    var errorThreshold: Int = 5,
    var maxStrokes: Int = 8,
    var addFeedCount: Int = 10
) {

    /** 推送给 JS 引擎的 JSON（字段形状与 qqfarm_bot.js 的 DEFAULT_CFG 一致）。 */
    fun toJsJson(): String {
        val root = JSONObject()
        root.put("activityMonitor", activityMonitorEnabled)
        root.put("enabled", enabled)
        root.put("intervalMin", intervalMin)
        root.put("smartSchedule", smartSchedule)
        root.put("notifyOnHarvest", notifyOnHarvest)
        root.put("autoRefreshUi", autoRefreshUi)
        root.put("jitterPct", jitterPct)

        val farm = JSONObject()
        farm.put("harvest", harvest)
        farm.put("removeDead", removeDead)
        farm.put("care", care)
        farm.put("plant", plant)
        farm.put("sell", sell)
        farm.put("dailyTask", farmDailyTask)
        farm.put("petTravel", farmPetTravel)
        root.put("farm", farm)

        val ranch = JSONObject()
        ranch.put("enabled", ranchEnabled)
        ranch.put("harvest", ranchHarvest)
        ranch.put("place", ranchPlace)
        ranch.put("feed", ranchFeed)
        ranch.put("cleanStroke", ranchCleanStroke)
        ranch.put("upgrade", ranchUpgrade)
        ranch.put("dailyTask", ranchDailyTask)
        root.put("ranch", ranch)

        val welfare = JSONObject()
        welfare.put("mallDailyFree", mallDailyFree)
        welfare.put("dailyShare", dailyShare)
        welfare.put("mysteryShop", mysteryShop)
        welfare.put("rareShop", rareShop)
        welfare.put("autoActivity", autoActivity)
        welfare.put("claimMail", claimMail)
        root.put("friend", JSONObject().put("steal", friendSteal))
        root.put("welfare", welfare)

        root.put("plantStrategy", plantStrategy)
        root.put("seedId", seedId)
        root.put("delayMin", delayMin)
        root.put("delayMax", delayMax)
        root.put("errorThreshold", errorThreshold)
        root.put("maxStrokes", maxStrokes)
        root.put("addFeedCount", addFeedCount)
        return root.toString()
    }

    fun toUiJson(): String {
        val o = JSONObject(toJsJson()) // Includes scheduling and notification settings.
        o.put("headlessOnClick", headlessOnClick)
        o.put("headlessOnAuto", headlessOnAuto)
        o.put("farmHarvest", harvest)
        o.put("farmCare", care)
        o.put("farmTask", farmDailyTask)
        o.put("farmPetTravel", farmPetTravel)
        o.put("ranchAll", ranchHarvest || ranchPlace || ranchFeed || ranchCleanStroke)
        o.put("ranchUpgrade", ranchUpgrade)
        o.put("welfareAll", mallDailyFree || dailyShare || mysteryShop || rareShop || autoActivity)
        o.put("ranchTask", ranchDailyTask)
        return o.toString()
    }

    fun writeTo(edit: SharedPreferences.Editor, includeCloud: Boolean = true) {
        edit.putBoolean(K.ENABLED, enabled)
        edit.putInt(K.INTERVAL, intervalMin)
        edit.putBoolean(K.SMART_SCHEDULE, smartSchedule)
        edit.putBoolean(K.NOTIFY_ON_HARVEST, notifyOnHarvest)
        if (includeCloud) {
            edit.putBoolean(K.HEADLESS_ON_CLICK, headlessOnClick)
            edit.putBoolean(K.HEADLESS_ON_AUTO, headlessOnAuto)
            edit.putBoolean(K.FREEFORM_ON_CLICK, freeformOnClick)
            edit.putBoolean(K.FREEFORM_AUTO_LAUNCH, freeformAutoLaunch)
            edit.putString(K.FREEFORM_WINDOW_STYLE, freeformWindowStyle)
            edit.putInt(K.FREEFORM_CORNER, freeformCorner)
            edit.putBoolean(K.FREEFORM_AUTO_CLOSE, freeformAutoClose)
            edit.putString(K.FREEFORM_LOCK_POLICY, freeformLockPolicy)
            edit.putBoolean(K.FREEFORM_LISTEN_NOTIFICATIONS, freeformListenNotifications)
            edit.putString(K.FREEFORM_LISTEN_PACKAGE, freeformListenPackage)
            edit.putBoolean(K.CLOUD_NOTIFY_ENABLED, cloudNotifyEnabled)
            edit.putString(K.CLOUD_NOTIFY_URL, cloudNotifyUrl)
            edit.putString(K.CLOUD_NOTIFY_TOKEN, cloudNotifyToken)
        } else {
            edit.remove(K.CLOUD_NOTIFY_ENABLED)
            edit.remove(K.CLOUD_NOTIFY_URL)
            edit.remove(K.CLOUD_NOTIFY_TOKEN)
        }
        edit.putBoolean(K.EXCLUDE_FROM_RECENTS, excludeFromRecents)
        edit.putBoolean(K.AUTO_REFRESH_UI, autoRefreshUi)
        edit.putInt(K.JITTER, jitterPct)
        edit.putBoolean(K.HARVEST, harvest)
        edit.putBoolean(K.REMOVE_DEAD, removeDead)
        edit.putBoolean(K.CARE, care)
        edit.putBoolean(K.PLANT, plant)
        edit.putBoolean(K.SELL, sell)
        edit.putBoolean(K.FARM_TASK, farmDailyTask)
        edit.putBoolean(K.FARM_PET_TRAVEL, farmPetTravel)
        edit.putString(K.STRATEGY, plantStrategy)
        edit.putLong(K.SEED_ID, seedId)
        edit.putBoolean(K.RANCH_ENABLED, ranchEnabled)
        edit.putBoolean(K.RANCH_HARVEST, ranchHarvest)
        edit.putBoolean(K.RANCH_PLACE, ranchPlace)
        edit.putBoolean(K.RANCH_FEED, ranchFeed)
        edit.putBoolean(K.RANCH_CLEAN, ranchCleanStroke)
        edit.putBoolean(K.RANCH_UPGRADE, ranchUpgrade)
        edit.putBoolean(K.RANCH_TASK, ranchDailyTask)
        edit.putBoolean(K.MALL_DAILY_FREE, mallDailyFree)
        edit.putBoolean(K.DAILY_SHARE, dailyShare)
        edit.putBoolean(K.MYSTERY_SHOP, mysteryShop)
        edit.putBoolean(K.HIDDEN_MENU, hiddenMenuUnlocked)
        edit.putBoolean(K.ACTIVITY_MONITOR, activityMonitorEnabled)
        edit.putBoolean(K.RARE_SHOP, rareShop)
        edit.putBoolean(K.AUTO_ACTIVITY, autoActivity)
        edit.putBoolean(K.CLAIM_MAIL, claimMail)
        edit.putBoolean(K.FRIEND_STEAL, friendSteal)
        edit.putInt(K.DELAY_MIN, delayMin)
        edit.putInt(K.DELAY_MAX, delayMax)
        edit.putInt(K.ERROR_THRESHOLD, errorThreshold)
        edit.putInt(K.MAX_STROKES, maxStrokes)
        edit.putInt(K.ADD_FEED, addFeedCount)
    }

    object K {
        const val CONFIG_UPDATED_AT = "config_updated_at"
        const val OVERLAY_UPDATED_AT = "overlay_updated_at"
        const val ENABLED = "enabled"
        const val INTERVAL = "interval_min"
        const val SMART_SCHEDULE = "smart_schedule"
        const val NOTIFY_ON_HARVEST = "notify_on_harvest"
        const val HEADLESS_ON_CLICK = "headless_on_click"
        const val HEADLESS_ON_AUTO = "headless_on_auto"
        const val FREEFORM_ON_CLICK = "freeform_on_click"
        const val FREEFORM_AUTO_LAUNCH = "freeform_auto_launch"
        const val FREEFORM_WINDOW_STYLE = "freeform_window_style"
        const val FREEFORM_CORNER = "freeform_corner"
        const val FREEFORM_AUTO_CLOSE = "freeform_auto_close"
        const val FREEFORM_LOCK_POLICY = "freeform_lock_policy"
        const val FREEFORM_LISTEN_NOTIFICATIONS = "freeform_listen_notifications"
        const val FREEFORM_LISTEN_PACKAGE = "freeform_listen_package"
        const val CLOUD_NOTIFY_ENABLED = "cloud_notify_enabled"
        const val CLOUD_NOTIFY_URL = "cloud_notify_url"
        const val CLOUD_NOTIFY_TOKEN = "cloud_notify_token"
        const val EXCLUDE_FROM_RECENTS = "exclude_from_recents"
        const val AUTO_REFRESH_UI = "auto_refresh_ui"
        const val JITTER = "jitter_pct"
        const val HARVEST = "farm_harvest"
        const val REMOVE_DEAD = "farm_remove_dead"
        const val CARE = "farm_care"
        const val PLANT = "farm_plant"
        const val SELL = "farm_sell"
        const val FARM_TASK = "farm_daily_task"
        const val FARM_PET_TRAVEL = "farm_pet_travel"
        const val STRATEGY = "plant_strategy"
        const val SEED_ID = "seed_id"
        const val RANCH_ENABLED = "ranch_enabled"
        const val RANCH_HARVEST = "ranch_harvest"
        const val RANCH_PLACE = "ranch_place"
        const val RANCH_FEED = "ranch_feed"
        const val RANCH_CLEAN = "ranch_clean_stroke"
        const val RANCH_UPGRADE = "ranch_upgrade"
        const val RANCH_TASK = "ranch_daily_task"
        const val MALL_DAILY_FREE = "welfare_mall_daily_free"
        const val DAILY_SHARE = "welfare_daily_share"
        const val MYSTERY_SHOP = "welfare_mystery_shop"
        const val HIDDEN_MENU = "hidden_menu_unlocked"
        const val ACTIVITY_MONITOR = "hidden_activity_monitor_enabled"
        const val RARE_SHOP = "welfare_rare_shop"
        const val AUTO_ACTIVITY = "welfare_auto_activity"
        const val CLAIM_MAIL = "welfare_claim_mail"
        const val FRIEND_STEAL = "friend_steal"
        const val DELAY_MIN = "delay_min"
        const val DELAY_MAX = "delay_max"
        const val ERROR_THRESHOLD = "error_threshold"
        const val MAX_STROKES = "max_strokes"
        const val ADD_FEED = "add_feed_count"
    }

    companion object {
        fun fromPrefs(p: SharedPreferences): FarmConfig {
            val d = FarmConfig()
            return FarmConfig(
                enabled = p.getBoolean(K.ENABLED, d.enabled),
                smartSchedule = p.getBoolean(K.SMART_SCHEDULE, d.smartSchedule),
                notifyOnHarvest = p.getBoolean(K.NOTIFY_ON_HARVEST, d.notifyOnHarvest),
                headlessOnClick = p.getBoolean(K.HEADLESS_ON_CLICK, false),
                headlessOnAuto = p.getBoolean(K.HEADLESS_ON_AUTO, false),
                freeformOnClick = p.getBoolean(K.FREEFORM_ON_CLICK, d.freeformOnClick),
                freeformAutoLaunch = p.getBoolean(K.FREEFORM_AUTO_LAUNCH, d.freeformAutoLaunch),
                freeformWindowStyle = p.getString(K.FREEFORM_WINDOW_STYLE, d.freeformWindowStyle).orEmpty(),
                freeformCorner = p.getInt(K.FREEFORM_CORNER, d.freeformCorner),
                freeformAutoClose = p.getBoolean(K.FREEFORM_AUTO_CLOSE, d.freeformAutoClose),
                freeformLockPolicy = p.getString(K.FREEFORM_LOCK_POLICY, d.freeformLockPolicy).orEmpty(),
                freeformListenNotifications = p.getBoolean(K.FREEFORM_LISTEN_NOTIFICATIONS, d.freeformListenNotifications),
                freeformListenPackage = p.getString(K.FREEFORM_LISTEN_PACKAGE, d.freeformListenPackage).orEmpty(),
                cloudNotifyEnabled = p.getBoolean(K.CLOUD_NOTIFY_ENABLED, d.cloudNotifyEnabled),
                cloudNotifyUrl = p.getString(K.CLOUD_NOTIFY_URL, d.cloudNotifyUrl).orEmpty(),
                cloudNotifyToken = p.getString(K.CLOUD_NOTIFY_TOKEN, d.cloudNotifyToken).orEmpty(),
                excludeFromRecents = p.getBoolean(K.EXCLUDE_FROM_RECENTS, d.excludeFromRecents),
                autoRefreshUi = p.getBoolean(K.AUTO_REFRESH_UI, d.autoRefreshUi),
                intervalMin = p.getInt(K.INTERVAL, d.intervalMin).coerceIn(3, 60),
                jitterPct = p.getInt(K.JITTER, d.jitterPct).coerceIn(0, 50),
                harvest = p.getBoolean(K.HARVEST, d.harvest),
                removeDead = p.getBoolean(K.REMOVE_DEAD, d.removeDead),
                care = p.getBoolean(K.CARE, d.care),
                plant = p.getBoolean(K.PLANT, d.plant),
                sell = p.getBoolean(K.SELL, d.sell),
                farmDailyTask = p.getBoolean(K.FARM_TASK, d.farmDailyTask),
                farmPetTravel = p.getBoolean(K.FARM_PET_TRAVEL, d.farmPetTravel),
                plantStrategy = p.getString(K.STRATEGY, d.plantStrategy) ?: "bag",
                seedId = p.getLong(K.SEED_ID, d.seedId),
                ranchEnabled = p.getBoolean(K.RANCH_ENABLED, d.ranchEnabled),
                ranchHarvest = p.getBoolean(K.RANCH_HARVEST, d.ranchHarvest),
                ranchPlace = p.getBoolean(K.RANCH_PLACE, d.ranchPlace),
                ranchFeed = p.getBoolean(K.RANCH_FEED, d.ranchFeed),
                ranchCleanStroke = p.getBoolean(K.RANCH_CLEAN, d.ranchCleanStroke),
                ranchUpgrade = p.getBoolean(K.RANCH_UPGRADE, d.ranchUpgrade),
                ranchDailyTask = p.getBoolean(K.RANCH_TASK, d.ranchDailyTask),
                mallDailyFree = p.getBoolean(K.MALL_DAILY_FREE, d.mallDailyFree),
                dailyShare = p.getBoolean(K.DAILY_SHARE, d.dailyShare),
                mysteryShop = p.getBoolean(K.MYSTERY_SHOP, d.mysteryShop),
                hiddenMenuUnlocked = p.getBoolean(K.HIDDEN_MENU, d.hiddenMenuUnlocked),
                activityMonitorEnabled = p.getBoolean(K.ACTIVITY_MONITOR, d.activityMonitorEnabled),
                rareShop = p.getBoolean(K.RARE_SHOP, d.rareShop),
                autoActivity = p.getBoolean(K.AUTO_ACTIVITY, d.autoActivity),
                claimMail = p.getBoolean(K.CLAIM_MAIL, d.claimMail),
                friendSteal = p.getBoolean(K.FRIEND_STEAL, d.friendSteal),
                delayMin = p.getInt(K.DELAY_MIN, d.delayMin).coerceIn(0, 20000),
                delayMax = p.getInt(K.DELAY_MAX, d.delayMax).coerceIn(0, 20000),
                errorThreshold = p.getInt(K.ERROR_THRESHOLD, d.errorThreshold).coerceIn(1, 50),
                maxStrokes = p.getInt(K.MAX_STROKES, d.maxStrokes).coerceIn(0, 30),
                addFeedCount = p.getInt(K.ADD_FEED, d.addFeedCount).coerceIn(1, 99)
            ).let {
                if (it.delayMax < it.delayMin) it.copy(delayMax = it.delayMin) else it
            }
        }
    }
}
