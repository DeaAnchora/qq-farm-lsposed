package io.github.deaanchora.qqfarm

import android.app.Activity
import android.app.ActivityManager
import android.graphics.Color
import android.os.Build
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView

@Suppress("DEPRECATION") // Explicit system bar colours and legacy edge-to-edge APIs.
internal fun Activity.stylePorcelainScroll(
    palette: PorcelainPalette, root: FrameLayout, scroll: ScrollView, content: View
) {
    root.background = AmbientBackdropDrawable(palette)
    window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS or
        WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION)
    window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
    window.statusBarColor = Color.TRANSPARENT
    window.navigationBarColor = Color.TRANSPARENT
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        window.navigationBarDividerColor = Color.TRANSPARENT
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        root.isForceDarkAllowed = false
        window.isStatusBarContrastEnforced = false
        window.isNavigationBarContrastEnforced = false
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        window.setDecorFitsSystemWindows(false)
        val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
            WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(if (palette.dark) 0 else mask, mask)
    } else {
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
            (if (palette.dark) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR)
    }

    val glow = ChampagneGlowScrollbarView(this, palette, fullBleed = true)
    root.addView(glow, glow.overlayLayoutParams())
    glow.attachTo(scroll)

    // Keep the backdrop and scroll viewport full bleed; only inset the scrollable content.
    val baseLeft = content.paddingLeft
    val baseTop = content.paddingTop
    val baseRight = content.paddingRight
    val baseBottom = content.paddingBottom
    fun applySafePadding(left: Int, top: Int, right: Int, bottom: Int) {
        content.setPadding(baseLeft + left, baseTop + top, baseRight + right, baseBottom + bottom)
        glow.setRailInsets(top, bottom, right)
    }
    root.setOnApplyWindowInsetsListener { _, insets ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val ime = insets.getInsets(WindowInsets.Type.ime())
            applySafePadding(sys.left, sys.top, sys.right, maxOf(sys.bottom, ime.bottom))
        } else {
            // Legacy adjustResize reports keyboard occlusion in the system-window bottom inset.
            val cutout = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) insets.displayCutout else null
            applySafePadding(
                maxOf(insets.systemWindowInsetLeft, cutout?.safeInsetLeft ?: 0),
                maxOf(insets.systemWindowInsetTop, cutout?.safeInsetTop ?: 0),
                maxOf(insets.systemWindowInsetRight, cutout?.safeInsetRight ?: 0),
                maxOf(insets.systemWindowInsetBottom, cutout?.safeInsetBottom ?: 0)
            )
        }
        insets
    }
    root.requestApplyInsets()
}

internal fun View.decoratePorcelain(palette: PorcelainPalette, styleControl: (View) -> Unit) {
    when (tag) {
        "heroCard", "glassCard" -> {
            val start = paddingStart
            val top = paddingTop
            val end = paddingEnd
            val bottom = paddingBottom
            background = GlassCardDrawable(palette, if (tag == "heroCard") 22 else 18)
            setPaddingRelative(start, top, end, bottom)
        }
        "primary" -> (this as TextView).setTextColor(palette.textPrimary)
        "secondary" -> (this as TextView).setTextColor(palette.textSecondary)
        "tertiary" -> (this as TextView).setTextColor(palette.textTertiary)
        "accent" -> (this as TextView).setTextColor(palette.accentInk)
        "divider" -> setBackgroundColor(palette.divider)
    }
    styleControl(this)
    if (this is ViewGroup) for (i in 0 until childCount) getChildAt(i).decoratePorcelain(palette, styleControl)
}

internal fun Button.stylePorcelainButton(palette: PorcelainPalette, primary: Boolean = false, pill: Boolean = false) {
    val radius = if (pill) 999 else 14
    val padding = palette.dp(if (pill) 12 else 6)
    backgroundTintList = null
    background = if (primary) PrimaryButtonDrawable(palette, radius) else GlassButtonDrawable(palette, radius)
    stateListAnimator = null
    letterSpacing = 0f
    setPaddingRelative(padding, 0, padding, 0)
    setTextColor(if (primary) palette.onPrimary else palette.accentInk)
}

internal fun TextView.stylePorcelainVersionBadge(palette: PorcelainPalette) {
    text = context.getString(R.string.version_badge_format, BuildConfig.VERSION_NAME)
    background = PillDrawable(palette, palette.accentSoft, palette.roseBorder)
    setTextColor(palette.accentInk)
    setPaddingRelative(palette.dp(10), palette.dp(4), palette.dp(10), palette.dp(4))
}

internal fun Activity.applyExcludeFromRecents(exclude: Boolean) {
    try {
        getSystemService(ActivityManager::class.java)?.appTasks?.forEach { task ->
            task.setExcludeFromRecents(exclude)
        }
    } catch (e: RuntimeException) {
        Log.w(C.TAG, "Unable to update recent tasks", e)
    }
}
