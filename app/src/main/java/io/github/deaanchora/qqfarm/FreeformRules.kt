package io.github.deaanchora.qqfarm

import java.net.URI

internal object FreeformRules {
    const val PN = "com.pocketnotify.app"
    const val EXTERNAL = "io.github.deaanchora.qqfarm.ACTION_EXTERNAL_HARVEST_NOTIFY"
    const val ENTER = "io.github.deaanchora.qqfarm.ACTION_FARM_ENTERED"
    const val DONE = "io.github.deaanchora.qqfarm.ACTION_FARM_CYCLE_DONE"

    fun headless(enabled: Boolean, force: Boolean, skipHeadless: Boolean) = !skipHeadless && (enabled || force)

    fun autoAllowed(freeformAuto: Boolean, headlessAuto: Boolean) = freeformAuto || headlessAuto
    fun autoFallbackToWindow(freeformAuto: Boolean, source: String?) = freeformAuto && source?.startsWith("auto:") == true

    fun missingStack(status: String) = status.lineSequence().any { line ->
        line.startsWith("AppLockActivity=") && "stackId=null" in line.split(' ')
    }

    fun safe(url: String?): Boolean = url != null && url.length <= 2048 && url.startsWith("mqqapi://") &&
        url.none { it.isISOControl() || it in "'`$\\" } && runCatching { URI(url).host != null }.getOrDefault(false)

    fun matches(pkg: String, configured: String, tag: String, fields: List<String>): Boolean =
        (pkg == PN || (configured.isNotBlank() && pkg == configured)) &&
            !tag.startsWith("pn_preview:") && (tag.contains("qq-farm") ||
            fields.any { it.contains("QQ农牧场") || it.contains("QQ经典农场") })

    fun duplicate(now: Long, last: Long, key: String, seen: Set<String>) =
        (last > 0 && now - last in 0L until 45_000L) || (key.isNotBlank() && key in seen)

    fun live(now: Long, start: Long, duration: Long) = start > 0 && now - start in 0L until duration

    fun canClose(now: Long, start: Long, auto: Boolean, enabled: Boolean, task: Int, received: Int) =
        auto && enabled && task > 0 && task == received && live(now, start, 180_000L)
}
