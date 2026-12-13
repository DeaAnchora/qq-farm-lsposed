package io.github.deaanchora.qqfarm

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class AboutActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_about)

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
        applyExcludeFromRecents(ConfigStore.loadInApp(this).excludeFromRecents)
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
