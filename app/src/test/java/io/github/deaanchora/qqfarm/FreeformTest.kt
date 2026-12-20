package io.github.deaanchora.qqfarm

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

class FreeformTest {
    @Test fun settingsRoundTrip() {
        val data = mutableMapOf<Any?, Any?>()
        val editor = SharedPreferences.Editor::class.java
        val prefs = SharedPreferences::class.java
        val writer = Proxy.newProxyInstance(editor.classLoader, arrayOf(editor)) { self, method, args ->
            when (method.name) {
                "remove" -> data.remove(args[0])
                "apply" -> Unit
                else -> {
                    check(method.name.startsWith("put"))
                    data[args[0]] = args[1]
                }
            }
            self
        } as SharedPreferences.Editor
        val reader = Proxy.newProxyInstance(prefs.classLoader, arrayOf(prefs)) { _, method, args ->
            when (method.name) {
                "contains" -> data.containsKey(args[0])
                else -> data[args[0]] ?: args[1]
            }
        } as SharedPreferences
        val cfg = FarmConfig(headlessOnClick = true, headlessOnAuto = true,
            freeformOnClick = false, freeformAutoLaunch = true, freeformWindowStyle = "pin",
            freeformCorner = 4, freeformAutoClose = false, freeformLockPolicy = "always",
            freeformListenNotifications = true, freeformListenPackage = "example.push")
        cfg.writeTo(writer, includeCloud = false)
        assertFalse(data.keys.any { it.toString().startsWith("freeform_") })
        assertEquals(FarmConfig(), FarmConfig.fromPrefs(reader))
        cfg.writeTo(writer)
        assertEquals(cfg, FarmConfig.fromPrefs(reader))
    }

    @Test fun freeformStackStatus() {
        for (locked in listOf(true, false)) {
            assertTrue(FreeformRules.missingStack("AppLockActivity=$locked stackId=null windowState=null"))
            assertFalse(FreeformRules.missingStack("AppLockActivity=$locked stackId=42 windowState=1"))
        }
        assertFalse(FreeformRules.missingStack(""))
    }

    @Test fun urls() {
        assertTrue(FreeformRules.safe(HarvestNotifier.FARM_LAUNCH_URI))
        for (value in listOf(null, "https://example.invalid", "mqqapi://", "mqqapi://a/'", "mqqapi://a/\n", "intent://test")) {
            assertFalse(FreeformRules.safe(value))
        }
    }

    @Test fun matching() {
        val pn = FreeformRules.PN
        assertTrue(FreeformRules.matches(pn, "", "qq-farm:123", emptyList()))
        assertFalse(FreeformRules.matches(pn, "", "pn_preview:qq-farm", listOf("QQ经典农场")))
        assertTrue(FreeformRules.matches("push", "push", "", listOf("QQ农牧场")))
        assertFalse(FreeformRules.matches("other", "push", "", listOf("QQ农牧场")))
        assertFalse(FreeformRules.matches(pn, "", "", listOf("other")))
    }

    @Test fun cooldown() {
        assertTrue(FreeformRules.duplicate(45000, 1, "new", emptySet()))
        assertFalse(FreeformRules.duplicate(45001, 1, "new", emptySet()))
        assertTrue(FreeformRules.duplicate(45001, 1, "old", setOf("old")))
    }

    @Test fun closeGuard() {
        assertTrue(FreeformRules.canClose(180000, 1, true, true, 4, 4))
        assertFalse(FreeformRules.canClose(180001, 1, true, true, 4, 4))
        assertFalse(FreeformRules.canClose(10, 1, false, true, 4, 4))
        assertFalse(FreeformRules.canClose(10, 1, true, false, 4, 4))
        assertFalse(FreeformRules.canClose(10, 1, true, true, 4, 5))
        assertFalse(FreeformRules.live(7200001, 1, 7200000))
    }
}
