package io.github.deaanchora.qqfarm

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.Switch
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

internal class UnlockTaps {
    private var last = 0L
    private var count = 0
    fun tap(now: Long): Int {
        if (now - last > 1500 || count == 7) count = 0
        last = now
        return ++count
    }
}

internal fun Activity.bindHiddenUnlock(id: Int, reveal: () -> Unit) {
    val taps = UnlockTaps()
    var toast: Toast? = null
    findViewById<View>(id).setOnClickListener {
        if (ConfigStore.loadInApp(this).hiddenMenuUnlocked) return@setOnClickListener
        val count = taps.tap(SystemClock.elapsedRealtime())
        if (count < 4) return@setOnClickListener
        toast?.cancel()
        val message = if (count == 7) {
            ConfigStore.saveHiddenSettings(this, unlocked = true)
            reveal()
            "已解锁隐藏选项"
        } else "再点击 ${7 - count} 次解锁隐藏选项"
        toast = Toast.makeText(this, message, Toast.LENGTH_SHORT).also { it.show() }
    }
}

class AboutActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_about)

        bindHiddenUnlock(R.id.aboutVersionBadge) { refreshMonitor() }
        findViewById<Button>(R.id.btnTestActivityNotify).setOnClickListener {
            val sent = HarvestNotifier.postNewActivityNotification(this, "农牧场新活动提醒（测试）", "新活动通知已开启")
            if (!sent) Toast.makeText(this, "请检查系统通知权限和新活动通知渠道", Toast.LENGTH_LONG).show()
        }
        findViewById<Button>(R.id.btnResetActivityBaseline).setOnClickListener {
            ActivityMonitor.reset(this)
            refreshMonitor()
            Toast.makeText(this, "已清空记录，下次检查将重新提醒当前活动", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btnHideHiddenMenu).setOnClickListener {
            ConfigStore.saveHiddenSettings(this, unlocked = false)
            refreshMonitor()
            Toast.makeText(this, "选项已隐藏，通知设置保持不变", Toast.LENGTH_SHORT).show()
        }
        val palette = porcelainPalette(this)
        val root = findViewById<FrameLayout>(R.id.aboutRoot)
        stylePorcelainScroll(palette, root, findViewById<ScrollView>(R.id.aboutScroll), findViewById(R.id.aboutContent))
        root.decoratePorcelain(palette) { view ->
            if (view is Button) view.stylePorcelainButton(palette, pill = view.id == R.id.btnAboutBack)
        }
        findViewById<TextView>(R.id.aboutVersionBadge).stylePorcelainVersionBadge(palette)
        findViewById<Button>(R.id.btnAboutBack).setOnClickListener { finish() }

        bindLink(R.id.btnOpenGithubProfile, R.id.btnCopyGithubProfile, R.string.about_github_profile_url,
            R.string.about_github_profile)
        bindLink(R.id.btnOpenGithubRepo, R.id.btnCopyGithubRepo, R.string.about_github_repo_url,
            R.string.about_github_repo)
        bindLink(R.id.btnOpenLsposedRepo, R.id.btnCopyLsposedRepo, R.string.about_lsposed_repo_url,
            R.string.about_lsposed_repo)
        applyExcludeFromRecents(ConfigStore.loadInApp(this).excludeFromRecents)
    }

    override fun onResume() {
        super.onResume()
        refreshMonitor()
        applyExcludeFromRecents(ConfigStore.loadInApp(this).excludeFromRecents)
    }

    private fun refreshMonitor() {
        val cfg = ConfigStore.loadInApp(this)
        val card = findViewById<View>(R.id.cardHiddenActivityMonitor)
        card.visibility = if (cfg.hiddenMenuUnlocked) View.VISIBLE else View.GONE
        if (!cfg.hiddenMenuUnlocked) return
        findViewById<Switch>(R.id.switchActivityMonitor).apply {
            setOnCheckedChangeListener(null)
            isChecked = cfg.activityMonitorEnabled
            setOnCheckedChangeListener { _, checked ->
                ConfigStore.saveHiddenSettings(this@AboutActivity, monitor = checked)
                if (checked && android.os.Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 71)
                }
            }
        }
        findViewById<TextView>(R.id.tvActivityMonitorStatus).text = ActivityMonitor.readStatus(this)
    }

    private fun bindLink(openId: Int, copyId: Int, urlRes: Int, labelRes: Int) {
        val url = getString(urlRes)
        findViewById<Button>(openId).setOnClickListener { openLink(url) }
        findViewById<Button>(copyId).apply {
            contentDescription = getString(R.string.about_copy_target, getString(labelRes))
            setOnClickListener { copyLink(url) }
        }
    }

    private fun openLink(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            copyLink(url, openFailed = true)
        } catch (_: RuntimeException) {
            copyLink(url, openFailed = true)
        }
    }

    private fun copyLink(url: String, openFailed: Boolean = false) {
        val copied = try {
            getSystemService(ClipboardManager::class.java)?.let { clipboard ->
                clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.about_link_clip_label), url))
                true
            } ?: false
        } catch (_: RuntimeException) {
            false
        }
        val message = when {
            copied && openFailed -> R.string.about_open_failed_copied
            openFailed -> R.string.about_open_and_copy_failed
            copied -> R.string.about_link_copied
            else -> R.string.about_copy_failed
        }
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
