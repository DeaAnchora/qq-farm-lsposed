package io.github.deaanchora.qqfarm

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

internal data class ActivityEntry(
    val id: String,
    val scene: Int,
    val name: String,
    val bodyTag: Int,
    val supported: Boolean,
    val noAuto: Boolean = false
) {
    fun summary(): String {
        val sceneName = when (scene) {
            1 -> "农场"
            2 -> "牧场"
            3 -> "餐厅"
            else -> "场景$scene"
        }
        val status = when {
            supported -> "已自动适配"
            noAuto -> "无需自动"
            bodyTag > 0 -> "待适配 body=$bodyTag"
            else -> "待适配"
        }
        return "[$sceneName] $name（$status）"
    }
}

internal object ActivityMonitor {
    const val ACTION_REPORT_ACTIVITIES = "io.github.deaanchora.qqfarm.ACTION_REPORT_ACTIVITIES"
    const val EXTRA_ACTIVITIES_JSON = "activities_json"
    const val MAX_CHARS = 65536
    private const val KNOWN = "known_ids"
    private const val RECENT = "recent_json"
    private const val CHECKED = "last_checked_at"
    private fun prefs(context: Context) = context.getSharedPreferences("qqfarm_activity_monitor", Context.MODE_PRIVATE)

    fun isValidReportPayload(rawJson: String?): Boolean =
        rawJson != null && rawJson.length in 2..MAX_CHARS

    fun diffNewActivities(knownIds: Set<String>, incoming: List<ActivityEntry>) =
        incoming.distinctBy { it.id }.filterNot { it.id in knownIds }

    fun updatedIds(known: Set<String>, incoming: List<ActivityEntry>): List<String> {
        val ids = incoming.mapTo(linkedSetOf()) { it.id }
        return (known.filterNot { it in ids } + ids).takeLast(500)
    }

    private fun array(raw: String?) = runCatching { JSONArray(raw ?: "[]") }.getOrNull()

    internal fun entries(data: JSONArray): List<ActivityEntry> = buildList {
        for (i in 0 until minOf(100, data.length())) {
            val item = data.optJSONObject(i) ?: continue
            val id = item.optString("id").toLongOrNull()?.takeIf { it > 0 } ?: continue
            val scene = item.optInt("scene")
            if (scene !in 1..3) continue
            val name = (item.opt("name") as? String)?.take(80)?.replace(Regex("[\\p{Cntrl}]+"), " ")?.trim()
            if (name.isNullOrEmpty()) continue
            add(
                ActivityEntry(
                    id = id.toString(),
                    scene = scene,
                    name = name,
                    bodyTag = item.optInt("bodyTag"),
                    supported = item.optBoolean("supported"),
                    noAuto = item.optBoolean("noAuto", false)
                )
            )
        }
    }.distinctBy { it.id }

    internal fun serializeEntries(items: List<ActivityEntry>): JSONArray {
        val recent = JSONArray()
        for (entry in items) {
            recent.put(
                JSONObject()
                    .put("id", entry.id)
                    .put("scene", entry.scene)
                    .put("name", entry.name)
                    .put("bodyTag", entry.bodyTag)
                    .put("supported", entry.supported)
                    .put("noAuto", entry.noAuto)
            )
        }
        return recent
    }

    @Synchronized fun handleReport(context: Context, rawJson: String) {
        if (!ConfigStore.loadInApp(context).activityMonitorEnabled || rawJson.length > MAX_CHARS) return
        val data = array(rawJson) ?: return
        val incoming = entries(data)
        if (incoming.isEmpty() && data.length() != 0) return
        val prefs = prefs(context)
        val stored = array(prefs.getString(KNOWN, null)) ?: JSONArray()
        val known = (0 until stored.length()).mapTo(linkedSetOf()) { stored.optString(it) }
        val fresh = diffNewActivities(known, incoming)
        val recent = serializeEntries(incoming)
        prefs.edit().putString(KNOWN, JSONArray(updatedIds(known, incoming)).toString())
            .putString(RECENT, recent.toString()).putLong(CHECKED, System.currentTimeMillis()).apply()
        if (fresh.isEmpty()) return
        val title = "发现 ${fresh.size} 项农牧场新活动"
        val body = fresh.joinToString("\n", limit = 6, truncated = "…") { it.summary() }
        val posted = HarvestNotifier.postNewActivityNotification(context, title, body)
        LogBus.add("info", "$title${if (posted) "" else "（通知未发送）"}：$body")
    }

    @Synchronized fun reset(context: Context) { prefs(context).edit().remove(KNOWN).apply() }

    fun readStatus(context: Context): String {
        val prefs = prefs(context)
        val count = array(prefs.getString(KNOWN, null))?.length() ?: 0
        val time = prefs.getLong(CHECKED, 0L)
        val last = if (time == 0L) "尚未检查" else DateFormat.getDateTimeInstance().format(Date(time))
        val recent = entries(array(prefs.getString(RECENT, null)) ?: JSONArray())
        return (listOf("已记录 $count 项 · 上次检查：$last") + recent.take(5).map { it.summary() }).joinToString("\n")
    }
}
