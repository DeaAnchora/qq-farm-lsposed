package io.github.deaanchora.qqfarm

import io.github.deaanchora.qqfarm.FarmConfig.K
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ConfigStoreMergeTest {
    private val base = FarmConfig(
        headlessOnClick = true, headlessOnAuto = true,
        errorThreshold = 20, intervalMin = 25, jitterPct = 12, delayMin = 1200, delayMax = 2400,
        plantStrategy = "fixed", seedId = 77L, sell = true, maxStrokes = 3, addFeedCount = 4,
        excludeFromRecents = false, cloudNotifyEnabled = true, cloudNotifyUrl = "test",
        cloudNotifyToken = "placeholder", freeformOnClick = false, freeformAutoLaunch = true,
        freeformWindowStyle = "pin", freeformCorner = 4, freeformAutoClose = false,
        freeformLockPolicy = "always", freeformListenNotifications = true, freeformListenPackage = "test"
    )
    private val legacy = mapOf(K.ERROR_THRESHOLD to 5, K.ENABLED to false, K.RANCH_CLEAN to true)

    @Test fun monitorSettingsRoundTripWithoutOverlayOverrides() {
        val data = mutableMapOf<String, Any?>()
        val prefs = android.content.SharedPreferences::class.java
        val edit = android.content.SharedPreferences.Editor::class.java
        val writer = java.lang.reflect.Proxy.newProxyInstance(edit.classLoader, arrayOf(edit)) { proxy, method, args ->
            require(method.name.startsWith("put"))
            data[args[0] as String] = args[1]
            proxy
        } as android.content.SharedPreferences.Editor
        val reader = java.lang.reflect.Proxy.newProxyInstance(prefs.classLoader, arrayOf(prefs)) { _, method, args ->
            require(method.name.startsWith("get"))
            data[args[0]] ?: args[1]
        } as android.content.SharedPreferences
        val defaults = FarmConfig.fromPrefs(reader)
        assertFalse(defaults.hiddenMenuUnlocked)
        assertFalse(defaults.activityMonitorEnabled)
        val enabled = defaults.copy(hiddenMenuUnlocked = true, activityMonitorEnabled = true)
        enabled.writeTo(writer)
        assertEquals(true, data["hidden_menu_unlocked"])
        assertEquals(true, data["hidden_activity_monitor_enabled"])
        assertEquals(enabled, FarmConfig.fromPrefs(reader))
        assertFalse(K.HIDDEN_MENU in OverlaySettings.switches(enabled))
        assertFalse(K.ACTIVITY_MONITOR in OverlaySettings.switches(enabled))
        assertEquals(enabled, OverlaySettings.merge(enabled, 0L, mapOf(K.ACTIVITY_MONITOR to false)))
    }

    @Test fun mailAndFriendSwitchesAreIndependent() {
        val flags = OverlaySettings.switches(base)
        assertEquals(true, flags["welfare_claim_mail"])
        assertEquals(false, flags["friend_steal"])
        assertEquals(base.copy(friendSteal = true), OverlaySettings.merge(base, 0L, mapOf(K.FRIEND_STEAL to true)))
        assertEquals(base.copy(claimMail = false), OverlaySettings.merge(base, 0L, mapOf(K.CLAIM_MAIL to false)))
    }

    @Test fun rareShopDefaultsOnAndRoundTripsIndependently() {
        assertEquals(true, base.rareShop)
        val off = base.copy(rareShop = false)
        assertEquals(false, OverlaySettings.switches(off)["welfare_rare_shop"])
        assertEquals(off, OverlaySettings.merge(base, 0L, OverlaySettings.switches(off)))
        assertEquals(base, OverlaySettings.merge(off, 0L, OverlaySettings.switches(base)))
        assertFalse(OverlaySettings.merge(off, 0L, legacy).rareShop)
    }

    @Test fun autoActivityDefaultsOnAndRoundTripsIndependently() {
        assertEquals(true, base.autoActivity)
        val off = base.copy(autoActivity = false)
        assertEquals(false, OverlaySettings.switches(off)["welfare_auto_activity"])
        assertEquals(off, OverlaySettings.merge(base, 0L, OverlaySettings.switches(off)))
        assertEquals(base, OverlaySettings.merge(off, 0L, OverlaySettings.switches(base)))
        assertFalse(OverlaySettings.merge(off, 0L, legacy).autoActivity)
    }

    @Test fun petTravelDefaultsOnAndRoundTripsIndependently() {
        assertEquals(true, base.farmPetTravel)
        val off = base.copy(farmPetTravel = false)
        assertEquals(false, OverlaySettings.switches(off)["farm_pet_travel"])
        assertEquals(off, OverlaySettings.merge(base, 0L, OverlaySettings.switches(off)))
        assertEquals(base, OverlaySettings.merge(off, 0L, OverlaySettings.switches(base)))
        assertFalse(OverlaySettings.merge(off, 0L, legacy).farmPetTravel)
    }

    @Test fun ranchUpgradeDefaultsOnAndRoundTripsIndependently() {
        assertEquals(true, base.ranchUpgrade)
        val off = base.copy(ranchUpgrade = false)
        assertEquals(false, OverlaySettings.switches(off)["ranch_upgrade"])
        assertEquals(off, OverlaySettings.merge(base, 0L, OverlaySettings.switches(off)))
        assertEquals(base, OverlaySettings.merge(off, 0L, OverlaySettings.switches(base)))
        assertFalse(OverlaySettings.merge(off, 0L, legacy).ranchUpgrade)
    }

    @Test fun legacySnapshotOnlyOverridesPresentSwitches() {
        assertEquals(base.copy(enabled = false), OverlaySettings.merge(base, 0L, legacy))
    }

    @Test fun moduleSaveSupersedesLegacyAndDatedOverlays() {
        val saved = base.copy(ranchCleanStroke = false)
        assertEquals(saved, OverlaySettings.merge(saved, 2L, legacy))
        assertEquals(saved, OverlaySettings.merge(saved, 2L, legacy + (K.OVERLAY_UPDATED_AT to 1L)))
    }

    @Test fun newerOrEqualOverlayOnlyChangesSwitches() {
        val off = FarmConfig(enabled = false, smartSchedule = false, notifyOnHarvest = false,
            autoRefreshUi = false, harvest = false, removeDead = false, care = false, plant = false,
            farmDailyTask = false, farmPetTravel = false, ranchEnabled = false, ranchHarvest = false, ranchPlace = false,
            ranchFeed = false, ranchCleanStroke = false, ranchUpgrade = false, ranchDailyTask = false, mallDailyFree = false,
            dailyShare = false, mysteryShop = false, rareShop = false, autoActivity = false, claimMail = false, friendSteal = true)
        val switches = OverlaySettings.switches(off)
        assertEquals(24, switches.size)
        val dirty = switches + mapOf(K.OVERLAY_UPDATED_AT to 3L, K.ERROR_THRESHOLD to 5,
            K.HEADLESS_ON_CLICK to false, K.HEADLESS_ON_AUTO to false,
            K.DELAY_MIN to 800, K.DELAY_MAX to 1800, K.STRATEGY to "bag", K.INTERVAL to 10,
            K.SEED_ID to 0L, K.SELL to false, K.JITTER to 20, K.MAX_STROKES to 8, K.ADD_FEED to 10,
            K.EXCLUDE_FROM_RECENTS to true, K.CLOUD_NOTIFY_ENABLED to false, K.CLOUD_NOTIFY_URL to "",
            K.CLOUD_NOTIFY_TOKEN to "", K.FREEFORM_ON_CLICK to true, K.FREEFORM_AUTO_LAUNCH to false,
            K.FREEFORM_WINDOW_STYLE to "mini", K.FREEFORM_CORNER to 2, K.FREEFORM_AUTO_CLOSE to true,
            K.FREEFORM_LOCK_POLICY to "defer_unlock", K.FREEFORM_LISTEN_NOTIFICATIONS to false,
            K.FREEFORM_LISTEN_PACKAGE to "")
        val expected = base.copy(enabled = false, smartSchedule = false, notifyOnHarvest = false,
            autoRefreshUi = false, harvest = false, removeDead = false, care = false, plant = false,
            farmDailyTask = false, farmPetTravel = false, ranchEnabled = false, ranchHarvest = false, ranchPlace = false,
            ranchFeed = false, ranchCleanStroke = false, ranchUpgrade = false, ranchDailyTask = false, mallDailyFree = false,
            dailyShare = false, mysteryShop = false, rareShop = false, autoActivity = false, claimMail = false, friendSteal = true)
        assertEquals(expected, OverlaySettings.merge(base, 2L, dirty))
        assertEquals(expected, OverlaySettings.merge(base, 3L, dirty))
    }

    @Test fun overlayCannotGrantNotificationPermission() {
        val overlay = mapOf(K.OVERLAY_UPDATED_AT to 2L, K.NOTIFY_ON_HARVEST to true)
        assertFalse(OverlaySettings.merge(base.copy(notifyOnHarvest = false), 1L, overlay).notifyOnHarvest)
    }
}
