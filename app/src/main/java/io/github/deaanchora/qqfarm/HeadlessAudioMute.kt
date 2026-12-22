package io.github.deaanchora.qqfarm

import android.app.Activity
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.SoundPool
import android.view.Display
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.util.WeakHashMap

internal class MuteState(private val transition: (Boolean) -> Unit) {
    private var headlessDisplay = false
    private var headlessSession = false
    @Volatile private var muted = false

    fun shouldMute() = muted

    @Synchronized fun display(id: Int?, headless: Boolean) {
        if (id == Display.DEFAULT_DISPLAY) return clear()
        if (id == null || id < 0) return
        headlessDisplay = headless
        publish()
    }

    @Synchronized fun setHeadlessSession(active: Boolean) {
        headlessSession = active
        publish()
    }

    @Synchronized fun clear() {
        headlessDisplay = false
        headlessSession = false
        publish()
    }

    private fun publish() {
        val next = headlessDisplay || headlessSession
        if (next == muted) return
        muted = next
        transition(next)
    }
}

internal object HeadlessAudioMute {
    private val state = MuteState { muted ->
        AudioHooks.applyVolumes(muted)
        ScriptBridge.pushHeadlessMute(muted)
        XposedBridge.log("[${C.TAG}] headless mute=$muted")
    }

    internal fun isHeadlessDisplay(displayId: Int?, displayName: String?, patrolDisplay: Int?,
                                   patrolSession: Long, nowMs: Long): Boolean {
        if (displayId == null || displayId == Display.DEFAULT_DISPLAY) return false
        return displayName == HeadlessDisplayHelper.VIRTUAL_DISPLAY_NAME ||
            (patrolDisplay != null && patrolDisplay > 0 && patrolDisplay == displayId &&
                FreeformRules.live(nowMs, patrolSession, 180_000L))
    }

    fun updateForActivity(act: Activity) {
        val id = runCatching { GameHooks.displayId(act) }.getOrNull() ?: return
        if (id == Display.DEFAULT_DISPLAY) return clear()
        if (id < 0 || !GameHooks.farmActive) return
        val name = GameHooks.displayName(act)
        val ipc = if (name == HeadlessDisplayHelper.VIRTUAL_DISPLAY_NAME) null
            else runCatching { ConfigStore.readPatrolIpc() }.getOrNull()
        state.display(id, isHeadlessDisplay(id, name, ipc?.display, ipc?.session ?: 0L, System.currentTimeMillis()))
    }

    fun shouldMute() = state.shouldMute()
    fun setHeadlessSession(active: Boolean) = state.setHeadlessSession(active)
    fun clear() = state.clear()
    fun installHooks() = AudioHooks.install()
}

private typealias Volume = Pair<Float, Float>

@Suppress("DEPRECATION")
private object AudioHooks {
    private val applyingInternal = ThreadLocal<Boolean>()
    private val players = WeakHashMap<MediaPlayer, Volume>()
    private val tracks = WeakHashMap<AudioTrack, Volume>()
    private val unity = 1f to 1f
    private val silent = 0f to 0f
    private var installed = false

    private fun apply(player: Any, volume: Volume) {
        val previous = applyingInternal.get()
        applyingInternal.set(true)
        try {
            val (left, right) = volume
            when (player) {
                is MediaPlayer -> player.setVolume(left, right)
                is AudioTrack -> {
                    if (left != right || runCatching { player.setVolume(left) }.getOrNull() != AudioTrack.SUCCESS) {
                        player.setStereoVolume(left, right)
                    }
                }
            }
        } catch (_: Throwable) {
            // A snapshot can include a player released on another thread.
        } finally {
            if (previous == null) applyingInternal.remove() else applyingInternal.set(previous)
        }
    }

    private fun <T : Any> snapshot(map: WeakHashMap<T, Volume>) = synchronized(map) {
        map.map { it.key to it.value }
    }

    fun applyVolumes(muted: Boolean) {
        snapshot(players).forEach { (p, v) -> apply(p, if (muted) silent else v) }
        snapshot(tracks).forEach { (p, v) -> apply(p, if (muted) silent else v) }
    }

    private fun attempt(name: String, install: () -> Unit) {
        try { install() } catch (_: Throwable) {
            XposedBridge.log("[${C.TAG}] audio hook unavailable: $name")
        }
    }

    private fun <T : Any> hookPlayer(type: Class<T>, map: WeakHashMap<T, Volume>, start: String) {
        fun register(instance: Any) {
            val player = type.cast(instance) ?: return
            synchronized(map) { map.getOrPut(player) { unity } }
            if (HeadlessAudioMute.shouldMute()) apply(player, silent)
        }
        attempt(type.simpleName) {
            XposedBridge.hookAllConstructors(type, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!param.hasThrowable()) register(param.thisObject)
                }
            })
        }
        attempt(start) {
            XposedHelpers.findAndHookMethod(type, start, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) = register(param.thisObject)
            })
        }
        fun volume(name: String, stereo: Boolean) = attempt(name) {
            val hook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (applyingInternal.get() == true) return
                    val player = type.cast(param.thisObject) ?: return
                    val left = param.args[0] as Float
                    val right = if (stereo) param.args[1] as Float else left
                    synchronized(map) { map[player] = left to right }
                    if (HeadlessAudioMute.shouldMute()) {
                        param.args[0] = 0f
                        if (stereo) param.args[1] = 0f
                        // Some AudioTrack implementations delegate mono to stereo.
                        if (!stereo) {
                            param.setObjectExtra("qqFarmMono", true)
                            applyingInternal.set(true)
                        }
                    }
                }
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!stereo && param.getObjectExtra("qqFarmMono") == true) applyingInternal.remove()
                }
            }
            if (stereo) XposedHelpers.findAndHookMethod(type, name, Float::class.java, Float::class.java, hook)
            else XposedHelpers.findAndHookMethod(type, name, Float::class.java, hook)
        }
        if (type == AudioTrack::class.java) {
            volume("setVolume", false)
            volume("setStereoVolume", true)
        } else volume("setVolume", true)
    }

    @Synchronized fun install() {
        if (installed) return
        installed = true
        val focus = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (HeadlessAudioMute.shouldMute()) param.result = AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
        }
        for (name in listOf("requestAudioFocus", "abandonAudioFocus", "abandonAudioFocusRequest")) {
            attempt(name) { XposedBridge.hookAllMethods(AudioManager::class.java, name, focus) }
        }
        hookPlayer(MediaPlayer::class.java, players, "start")
        hookPlayer(AudioTrack::class.java, tracks, "play")
        val pool = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (HeadlessAudioMute.shouldMute()) {
                    param.args[1] = 0f
                    param.args[2] = 0f
                }
            }
        }
        val i = Int::class.java
        val f = Float::class.java
        attempt("SoundPool.play") { XposedHelpers.findAndHookMethod(SoundPool::class.java, "play", i, f, f, i, i, f, pool) }
        attempt("SoundPool.setVolume") { XposedHelpers.findAndHookMethod(SoundPool::class.java, "setVolume", i, f, f, pool) }
    }
}
