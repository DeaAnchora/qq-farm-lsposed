package io.github.deaanchora.qqfarm

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal fun allowedBridgeCaller(method: String, caller: String?): Boolean = when (method) {
    "external_harvest" -> caller == FreeformRules.PN
    "enter", "done", "sync_harvest", "activity_report" -> caller == C.QQ_PKG
    else -> false
}

internal fun enterSession(patrol: Long?, display: Int, freeform: () -> Long): Long =
    patrol ?: if (display <= 0) freeform() else 0L

class BridgeProvider : ContentProvider() {
    companion object {
        const val AUTHORITY = "io.github.deaanchora.qqfarm.bridge"
        val URI: Uri = Uri.parse("content://$AUTHORITY")
    }

    private val main = Handler(Looper.getMainLooper())
    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (!allowedBridgeCaller(method, callingPackage) || extras == null) return null
        val appCtx = context?.applicationContext ?: return null
        if (method == "activity_report") {
            return try {
                ActivityMonitor.handleReport(appCtx, extras.getString("activities_json").orEmpty())
                Bundle.EMPTY
            } catch (e: RuntimeException) {
                Log.w(C.TAG, "Activity report rejected", e)
                null
            }
        }
        val onMain = Looper.myLooper() == main.looper
        val latch = CountDownLatch(1)
        var result: Bundle? = null
        val work = Runnable {
            var async = false
            try {
                val reply = Bundle()
                when (method) {
                    "external_harvest" -> {
                        val intent = Intent(FreeformRules.EXTERNAL).putExtras(extras)
                        if (onMain) {
                            Freeform.external(appCtx, intent)
                        } else {
                            // Keep the provider bound through the background service start.
                            Freeform.external(appCtx, intent) {
                                reply.putBoolean("handled", true)
                                result = reply
                                latch.countDown()
                            }
                            async = true
                            return@Runnable
                        }
                    }
                    "enter" -> {
                        val intent = Intent(FreeformRules.ENTER).putExtras(extras)
                        val patrol = HeadlessPatrolService.receipt(intent)
                        val session = enterSession(patrol, extras.getInt("display_id")) {
                            Freeform.receipt(appCtx, intent)
                        }
                        reply.putLong("session", session)
                        reply.putBoolean("headless", patrol != null && patrol > 0)
                    }
                    "done" -> {
                        val intent = Intent(FreeformRules.DONE).putExtras(extras)
                        if (HeadlessPatrolService.receipt(intent) == null && !extras.getBoolean("headless")) {
                            Freeform.receipt(appCtx, intent)
                        }
                    }
                    "sync_harvest" -> if (!HarvestAlarmReceiver.syncFromGame(appCtx, extras)) return@Runnable
                }
                reply.putBoolean("handled", true)
                result = reply
            } catch (e: RuntimeException) {
                Log.w(C.TAG, "Bridge failed: $method", e)
            } finally {
                if (!async) latch.countDown()
            }
        }
        if (onMain) {
            work.run()
            return result
        }
        if (!main.post(work)) return null
        try {
            if (latch.await(if (method == "external_harvest") 5L else 3L, TimeUnit.SECONDS)) return result
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        main.removeCallbacks(work)
        return null
    }
}
