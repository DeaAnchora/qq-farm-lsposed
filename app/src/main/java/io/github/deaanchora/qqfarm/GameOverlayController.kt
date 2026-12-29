package io.github.deaanchora.qqfarm

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 游戏内免权限悬浮控制球 + 控制面板。
 *
 * 全部使用 Android 原生控件与代码构建的 drawable：
 *  - 不依赖任何宿主资源 ID，不会出现 Resources$NotFoundException；
 *  - 挂载在宿主 Activity 的 DecorView 上，无需 SYSTEM_ALERT_WINDOW 权限；
 *  - 仅在 appId == 1112386029（《QQ经典农场》）时由 GameHooks 创建。
 */
class GameOverlayController(private val activity: Activity) {

    private val main = Handler(Looper.getMainLooper())

    private var palette = porcelainPalette(activity)
    private val safeInsets = Rect()
    private val root = object : FrameLayout(activity) {
        override fun onConfigurationChanged(newConfig: Configuration) {
            super.onConfigurationChanged(newConfig)
            post {
                val next = porcelainPalette(activity)
                if (attached && (palette.dark != next.dark || palette.density != next.density)) {
                    palette = next
                    ball.restyle(next)
                    val lp = ball.layoutParams as FrameLayout.LayoutParams
                    lp.width = dp(52)
                    lp.height = dp(52)
                    ball.layoutParams = lp
                    buildPanel()
                    fitOverlay()
                    refresh()
                }
            }
        }
    }
    private val ball = BallView(activity, palette)
    private var panelGlow: ChampagneGlowScrollbarView? = null
    private val panel = object : FrameLayout(activity) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            // The content, not the glow, determines the wrap-content panel height.
            panelGlow?.let { glow ->
                glow.measure(MeasureSpec.makeMeasureSpec(glow.layoutParams.width, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(measuredHeight, MeasureSpec.EXACTLY))
            }
        }
    }
    private lateinit var panelBody: LinearLayout
    private lateinit var quickRows: LinearLayout
    private lateinit var quickScroll: CappedScrollView
    private lateinit var panelScroll: CappedScrollView
    private lateinit var statusPill: TextView
    private var statusTone: String? = null
    private var stopButtonStyled = false
    private var shownLogs: List<LogEntry>? = null

    private lateinit var stateText: TextView
    private lateinit var diagText: TextView
    private lateinit var logText: TextView
    private lateinit var logScroll: CappedScrollView
    private lateinit var runButton: Button
    private lateinit var toggleButton: Button

    private lateinit var swSmartSchedule: ToggleRow
    private lateinit var swNotifyOnHarvest: ToggleRow
    private lateinit var swAutoRefreshUi: ToggleRow
    private lateinit var swFarmHarvest: ToggleRow
    private lateinit var swFarmCare: ToggleRow
    private lateinit var swFarmTask: ToggleRow
    private lateinit var swPetTravel: ToggleRow
    private lateinit var swRanch: ToggleRow
    private lateinit var swRanchUpgrade: ToggleRow
    private lateinit var swRanchTask: ToggleRow
    private lateinit var swRareShop: ToggleRow
    private lateinit var swAutoActivity: ToggleRow
    private lateinit var swClaimMail: ToggleRow
    private lateinit var swFriendSteal: ToggleRow
    private lateinit var swWelfare: ToggleRow

    private var panelVisible = false
    private var attached = false

    private val clock = SimpleDateFormat("HH:mm:ss", Locale.CHINA)
    private val countdownTick = object : Runnable {
        override fun run() {
            if (!attached || !panelVisible) return
            renderState()
            main.postDelayed(this, 1000L)
        }
    }

    private val onLogsChanged: () -> Unit = { main.post { refresh() } }

    // ------------------------------------------------------------------
    // 构建
    // ------------------------------------------------------------------
    fun attach(container: ViewGroup?) {
        if (attached) return
        // Activity 已销毁 / 正在结束：直接放弃，避免 BadTokenException 或挂到死窗口上
        if (activity.isFinishing || activity.isDestroyed) {
            LogBus.add("warn", "跳过悬浮球挂载：${activity.javaClass.simpleName} 正在结束")
            return
        }
        val decor = (activity.window?.decorView as? ViewGroup) ?: container ?: return

        root.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        root.clipChildren = false
        root.clipToPadding = false
        root.isClickable = false
        root.isFocusable = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) root.isForceDarkAllowed = false
        // 抬高层级：游戏是 SurfaceView/GLSurfaceView 时也不会盖住控制球
        root.elevation = dp(32).toFloat()

        buildBall()
        buildPanel()

        root.addView(ball)
        root.addView(panel)
        root.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) fitOverlay()
        }
        panel.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (panelVisible) positionPanelBesideBall()
        }
        root.setOnApplyWindowInsetsListener { _, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                safeInsets.set(safe.left, safe.top, safe.right, safe.bottom)
            } else {
                // Respect the host's legacy fullscreen flags; only cutouts are always unsafe.
                val cutout = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) insets.displayCutout else null
                safeInsets.set(cutout?.safeInsetLeft ?: 0, cutout?.safeInsetTop ?: 0,
                    cutout?.safeInsetRight ?: 0, cutout?.safeInsetBottom ?: 0)
            }
            fitOverlay()
            insets
        }
        panel.visibility = View.GONE

        decor.addView(root)
        root.requestApplyInsets()
        root.bringToFront()
        attached = true
        LogBus.add("info", "悬浮控制球已挂载到 ${activity.javaClass.simpleName}")

        LogBus.addListener(onLogsChanged)
        BridgeState.addListener(onLogsChanged)
        refresh()
    }

    fun detach() {
        if (!attached) return
        attached = false
        panelVisible = false
        main.removeCallbacks(countdownTick)
        LogBus.removeListener(onLogsChanged)
        BridgeState.removeListener(onLogsChanged)
        try {
            (root.parent as? ViewGroup)?.removeView(root)
        } catch (t: Throwable) {
        }
    }

    fun isAttached(): Boolean = attached && root.parent != null

    private val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
    private val match = ViewGroup.LayoutParams.MATCH_PARENT

    private fun dp(v: Int) = palette.dp(v)
    private fun vertical() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private fun horizontal() = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun label(value: String = "", size: Float = 12f, ink: Int = palette.textSecondary, bold: Boolean = false) =
        TextView(activity).apply {
            text = value
            textSize = size
            setTextColor(ink)
            if (bold) setTypeface(null, Typeface.BOLD)
        }

    private fun View.pad(x: Int, y: Int) = setPadding(dp(x), dp(y), dp(x), dp(y))

    private fun LinearLayout.append(view: View, height: Int = wrap, gap: Int = 0) =
        addView(view, LinearLayout.LayoutParams(match, height).apply { topMargin = dp(gap) })

    private fun action(value: String, primary: Boolean = false) = Button(activity).apply {
        text = value
        textSize = 12f
        isAllCaps = false
        letterSpacing = 0f
        setTypeface(null, Typeface.BOLD)
        minimumWidth = 0
        minimumHeight = 0
        minWidth = 0
        minHeight = 0
        stateListAnimator = null
        backgroundTintList = null
        background = if (primary) PrimaryButtonDrawable(palette, 11) else GlassButtonDrawable(palette, 11)
        setTextColor(if (primary) palette.onPrimary else palette.accentInk)
        pad(5, 0)
    }

    private class CappedScrollView(activity: Activity) : ScrollView(activity) {
        var maxHeight = Int.MAX_VALUE
            set(value) {
                if (field == value) return
                field = value
                requestLayout()
            }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val size = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) maxHeight
                else minOf(maxHeight, MeasureSpec.getSize(heightMeasureSpec))
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(size, MeasureSpec.AT_MOST))
        }
    }

    private fun buildBall() {
        val size = dp(52)
        ball.layoutParams = FrameLayout.LayoutParams(size, size).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            leftMargin = dp(12)
            topMargin = dp(140)
        }

        ball.setOnClickListener { togglePanel() }
        ball.setOnTouchListener(object : View.OnTouchListener {
            private var downRawX = 0f
            private var downRawY = 0f
            private var startLeft = 0
            private var startTop = 0
            private var moved = false

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                val lp = v.layoutParams as FrameLayout.LayoutParams
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = event.rawX
                        downRawY = event.rawY
                        startLeft = lp.leftMargin
                        startTop = lp.topMargin
                        moved = false
                        return true
                    }

                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - downRawX).toInt()
                        val dy = (event.rawY - downRawY).toInt()
                        if (Math.abs(dx) > dp(6) || Math.abs(dy) > dp(6)) moved = true
                        if (moved) {
                            lp.leftMargin = (startLeft + dx).coerceIn(ballMinX(), ballMaxX(lp.width))
                            lp.topMargin = (startTop + dy).coerceIn(ballMinY(), ballMaxY(lp.height))
                            v.layoutParams = lp
                            if (panelVisible) positionPanelBesideBall()
                        }
                        return true
                    }

                    MotionEvent.ACTION_UP -> {
                        if (!moved) v.performClick()
                        return true
                    }
                }
                return false
            }
        })
    }

    private fun buildPanel() {
        panel.removeAllViews()
        panel.background = GlassCardDrawable(palette, 20, isOverlay = true)
        panel.clipChildren = false
        panel.clipToPadding = false
        panel.liftGlass(palette, 8)
        panel.layoutParams = FrameLayout.LayoutParams(dp(312), wrap, Gravity.TOP or Gravity.LEFT)
        panel.isClickable = true
        statusTone = null
        stopButtonStyled = false
        shownLogs = null

        // An outer scroll fallback keeps every action reachable in landscape and with large text.
        panelScroll = CappedScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            clipGlassViewport(palette, 20)
        }
        panel.addView(panelScroll, FrameLayout.LayoutParams(match, wrap))
        panelBody = vertical().apply { setPadding(dp(12), dp(12), dp(27), dp(12)) }
        panelScroll.addView(panelBody, FrameLayout.LayoutParams(match, wrap))
        val header = horizontal()
        val names = vertical().apply {
            append(label("QQ FARM · v${BuildConfig.VERSION_NAME}", 9f, palette.textTertiary, bold = true).apply {
                letterSpacing = 0.12f
            })
            append(label("QQ 农牧场助手", 16f, palette.textPrimary, bold = true), gap = 2)
        }
        header.addView(names, LinearLayout.LayoutParams(0, wrap, 1f))
        statusPill = label(size = 11f, bold = true).apply { pad(8, 4) }
        header.addView(statusPill, LinearLayout.LayoutParams(wrap, wrap).apply { marginStart = dp(5) })
        val close = label("✕", 15f, palette.accentInk, bold = true).apply {
            gravity = Gravity.CENTER
            background = GlassButtonDrawable(palette, 18)
            contentDescription = "关闭控制面板"
            isFocusable = true
            setOnClickListener { togglePanel(false) }
        }
        header.addView(close, LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginStart = dp(8) })
        panelBody.append(header, gap = 7)

        stateText = label(size = 12f).apply {
            background = GlassCardDrawable(palette, 12)
            pad(10, 7)
            setLineSpacing(palette.px(2f), 1f)
        }
        panelBody.append(stateText, gap = 8)

        val actions = horizontal()
        runButton = action("立即运行一次", primary = true)
        runButton.setOnClickListener {
            ScriptBridge.requestRunOnce()
            LogBus.add("info", "已请求立即执行一次巡检")
        }
        toggleButton = action("开始自动巡检")
        toggleButton.setOnClickListener {
            val cur = GameHooks.currentConfig()
            if (BridgeState.running) {
                ScriptBridge.requestStop()
                cur.enabled = false
                GameHooks.saveAndPush(cur)
            } else {
                cur.enabled = true
                GameHooks.saveAndPush(cur)
                ScriptBridge.requestStart()
            }
            main.postDelayed({ refresh() }, 400)
        }
        actions.addView(runButton, LinearLayout.LayoutParams(0, dp(38), 1f))
        actions.addView(toggleButton, LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginStart = dp(8) })
        panelBody.append(actions, gap = 8)

        panelBody.append(label("QUICK CONTROLS · 快捷开关", 10f, palette.textTertiary, bold = true).apply {
            letterSpacing = 0.10f
        }, gap = 10)
        quickScroll = CappedScrollView(activity).apply {
            maxHeight = dp(210)
            isNestedScrollingEnabled = true
            background = GlassCardDrawable(palette, 12)
            clipToOutline = true
            pad(9, 1)
        }
        quickRows = vertical()
        quickScroll.addView(quickRows, FrameLayout.LayoutParams(match, wrap))
        panelBody.append(quickScroll, gap = 4)
        addQuickGroup("调度与提醒")
        swSmartSchedule = addSwitch("按成熟时间自动执行") { checked ->
            val c = GameHooks.currentConfig()
            c.smartSchedule = checked
            GameHooks.saveAndPush(c)
        }
        swNotifyOnHarvest = addSwitch("成熟时发系统通知提醒") { checked ->
            if (checked && !ConfigStore.readFromModule().notifyOnHarvest) {
                swNotifyOnHarvest.setCheckedSilently(false)
                Toast.makeText(activity, "请先在模块设置中开启本地收获提醒", Toast.LENGTH_SHORT).show()
                return@addSwitch
            }
            val c = GameHooks.currentConfig()
            c.notifyOnHarvest = checked
            GameHooks.saveAndPush(c)
            if (!checked || BridgeState.nextHarvestAt > 0L) {
                HarvestNotifyBridge.sync(
                    activity, checked, BridgeState.nextHarvestAt, BridgeState.nextHarvestReason,
                    BridgeState.farmNextAt, BridgeState.ranchNextAt
                )
            }
        }
        swAutoRefreshUi = addSwitch("操作后自动刷新游戏画面") { checked ->
            GameHooks.saveAndPush(GameHooks.currentConfig().copy(autoRefreshUi = checked))
        }

        addQuickGroup("农场打理")
        swFarmHarvest = addSwitch("自动收菜 / 铲枯 / 补种") { checked ->
            val c = GameHooks.currentConfig()
            c.harvest = checked
            c.removeDead = checked
            c.plant = checked
            GameHooks.saveAndPush(c)
        }
        swFarmCare = addSwitch("自动浇水 / 除草 / 捉虫") { checked ->
            val c = GameHooks.currentConfig(); c.care = checked; GameHooks.saveAndPush(c)
        }
        swFarmTask = addSwitch("农场每日任务与宝箱") { checked ->
            val c = GameHooks.currentConfig(); c.farmDailyTask = checked; GameHooks.saveAndPush(c)
        }
        swPetTravel = addSwitch("宠物自动出游") { checked ->
            val c = GameHooks.currentConfig(); c.farmPetTravel = checked; GameHooks.saveAndPush(c)
        }

        addQuickGroup("牧场打理")
        swRanch = addSwitch("收获 / 补养 / 添草 / 自动清扫") { checked ->
            val c = GameHooks.currentConfig()
            c.ranchHarvest = checked
            c.ranchPlace = checked
            c.ranchFeed = checked
            c.ranchCleanStroke = checked
            c.ranchEnabled = checked || c.ranchUpgrade || c.ranchDailyTask
            GameHooks.saveAndPush(c)
        }
        swRanchUpgrade = addSwitch("自动升级设施") { checked ->
            val c = GameHooks.currentConfig()
            c.ranchUpgrade = checked
            c.ranchEnabled = checked || c.ranchHarvest || c.ranchPlace || c.ranchFeed || c.ranchCleanStroke || c.ranchDailyTask
            GameHooks.saveAndPush(c)
        }
        swRanchTask = addSwitch("牧场任务与宝箱") { checked ->
            val c = GameHooks.currentConfig()
            c.ranchDailyTask = checked
            c.ranchEnabled = checked || c.ranchHarvest || c.ranchPlace || c.ranchFeed || c.ranchCleanStroke || c.ranchUpgrade
            GameHooks.saveAndPush(c)
        }


        addQuickGroup("福利与好友")
        swWelfare = addSwitch("商城每日 / 首分 / 神秘商人") { checked ->
            val c = GameHooks.currentConfig()
            c.mallDailyFree = checked
            c.dailyShare = checked
            c.mysteryShop = checked
            GameHooks.saveAndPush(c)
        }

        swRareShop = addSwitch("稀有商店") { checked ->
            val c = GameHooks.currentConfig()
            c.rareShop = checked
            GameHooks.saveAndPush(c)
        }

        swAutoActivity = addSwitch("活动领奖") { checked ->
            val c = GameHooks.currentConfig()
            c.autoActivity = checked
            GameHooks.saveAndPush(c)
        }

        swClaimMail = addSwitch("自动领取邮件奖励") { checked ->
            val c = GameHooks.currentConfig()
            c.claimMail = checked
            GameHooks.saveAndPush(c)
        }

        swFriendSteal = addSwitch("好友可偷作物与产物") { checked ->
            val c = GameHooks.currentConfig()
            c.friendSteal = checked
            GameHooks.saveAndPush(c)
        }

        val diagnostics = horizontal()
        diagnostics.addView(label("DIAGNOSTICS · 诊断日志", 10f, palette.textTertiary, bold = true).apply {
            letterSpacing = 0.10f
        }, LinearLayout.LayoutParams(0, wrap, 1f))
        val diagBtn = action("刷新诊断").apply {
            textSize = 11f
            pad(9, 0)
            setOnClickListener {
                ScriptBridge.requestDiag()
                main.postDelayed({ refresh() }, 300)
            }
        }
        diagnostics.addView(diagBtn, LinearLayout.LayoutParams(wrap, dp(32)))
        panelBody.append(diagnostics, gap = 9)
        diagText = label(size = 10.5f, ink = palette.unreadInk).apply {
            typeface = Typeface.MONOSPACE
            background = PillDrawable(palette, palette.unreadSoft, withAlpha(palette.unread, 92))
            pad(12, 7)
        }
        panelBody.append(diagText, gap = 4)

        logScroll = CappedScrollView(activity).apply {
            maxHeight = dp(120)
            isNestedScrollingEnabled = true
            background = GlassCardDrawable(palette, 12)
            clipToOutline = true
            pad(9, 6)
        }
        logText = label(size = 10.5f).apply {
            typeface = Typeface.MONOSPACE
            setLineSpacing(palette.px(2f), 1f)
        }
        logScroll.addView(logText, FrameLayout.LayoutParams(match, wrap))
        panelBody.append(logScroll, gap = 6)
        panelGlow = ChampagneGlowScrollbarView(activity, palette).also { glow ->
            panel.addView(glow, glow.overlayLayoutParams().apply { height = 0 })
            glow.attachTo(panelScroll)
        }
    }

    private fun addQuickGroup(title: String) {
        val gap = if (quickRows.childCount == 0) 2 else 10
        quickRows.append(label(title, 10.5f, palette.textTertiary, bold = true), gap = gap)
    }

    private fun addSwitch(text: String, onChange: (Boolean) -> Unit): ToggleRow {
        if (quickRows.getChildAt(quickRows.childCount - 1) is ToggleRow) quickRows.append(View(activity).apply {
            setBackgroundColor(palette.divider)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, dp(1))
        return ToggleRow(text, onChange).also { quickRows.append(it) }
    }

    private inner class ToggleRow(text: String, private val onChange: (Boolean) -> Unit) : LinearLayout(activity) {
        private val toggle = PorcelainToggleView(activity, palette)
        var isChecked: Boolean
            get() = toggle.checked
            set(value) {
                if (isChecked == value) return
                setCheckedSilently(value)
                onChange(value)
            }

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(42)
            pad(2, 5)
            isFocusable = true
            contentDescription = text
            addView(label(text, 12.5f, palette.textPrimary).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(0, wrap, 1f))
            addView(toggle, LinearLayout.LayoutParams(dp(44), dp(24)).apply { marginStart = dp(8) })
            setOnClickListener { isChecked = !isChecked }
        }

        fun setCheckedSilently(v: Boolean) { toggle.checked = v }

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.className = "android.widget.Switch"
            info.isCheckable = true
            info.isChecked = isChecked
        }
    }

    // ------------------------------------------------------------------
    // 交互
    // ------------------------------------------------------------------
    private fun togglePanel() = togglePanel(!panelVisible)

    private fun togglePanel(show: Boolean) {
        panelVisible = show
        main.removeCallbacks(countdownTick)
        panel.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            root.bringToFront()
            positionPanelBesideBall()
            refresh()
            main.postDelayed(countdownTick, 1000L)
        }
    }

    private fun ballMinX() = safeInsets.left
    private fun ballMinY() = safeInsets.top
    private fun ballMaxX(size: Int) = maxOf(ballMinX(), root.width - safeInsets.right - size)
    private fun ballMaxY(size: Int) = maxOf(ballMinY(), root.height - safeInsets.bottom - size)

    private fun fitOverlay() {
        if (root.width == 0 || root.height == 0) return
        val size = ball.layoutParams as FrameLayout.LayoutParams
        val x = size.leftMargin.coerceIn(ballMinX(), ballMaxX(size.width))
        val y = size.topMargin.coerceIn(ballMinY(), ballMaxY(size.height))
        if (x != size.leftMargin || y != size.topMargin) {
            size.leftMargin = x
            size.topMargin = y
            ball.layoutParams = size
        }
        val usableWidth = root.width - safeInsets.left - safeInsets.right
        val usableHeight = root.height - safeInsets.top - safeInsets.bottom
        val width = minOf(dp(312), usableWidth - dp(14)).coerceAtLeast(1)
        // On a narrow portrait display, leave room for the ball immediately above or below the panel.
        val reserveBall = usableWidth < width + size.width + dp(22) && usableHeight >= dp(310)
        panelScroll.maxHeight = (usableHeight - dp(12) - if (reserveBall) size.height + dp(6) else 0).coerceAtLeast(1)
        quickScroll.maxHeight = minOf(dp(210), (usableHeight * 0.34f).toInt()).coerceAtLeast(1)
        logScroll.maxHeight = minOf(dp(120), (usableHeight * 0.24f).toInt()).coerceAtLeast(1)
        val lp = panel.layoutParams
        if (lp.width != width) {
            lp.width = width
            panel.layoutParams = lp
        }
        if (panelVisible) positionPanelBesideBall()
    }

    private fun positionPanelBesideBall() {
        if (root.width == 0 || root.height == 0) return
        val anchor = ball.layoutParams as FrameLayout.LayoutParams
        val w = panel.layoutParams.width
        val h = panel.measuredHeight
        val gap = dp(6)
        val minX = safeInsets.left + gap
        val maxX = (root.width - safeInsets.right - w - dp(8)).coerceAtLeast(minX)
        val minY = safeInsets.top + gap
        val maxY = (root.height - safeInsets.bottom - h - gap).coerceAtLeast(minY)
        val rightOfBall = anchor.leftMargin + anchor.width + gap
        val leftOfBall = anchor.leftMargin - w - gap
        val below = anchor.topMargin + anchor.height + gap
        val above = anchor.topMargin - h - gap
        val y = anchor.topMargin.coerceIn(minY, maxY)
        val x = anchor.leftMargin.coerceIn(minX, maxX)
        val (px, py) = when {
            rightOfBall <= maxX -> rightOfBall.coerceAtLeast(minX) to y
            leftOfBall >= minX -> leftOfBall.coerceAtMost(maxX) to y
            below <= maxY -> x to below.coerceAtLeast(minY)
            above >= minY -> x to above.coerceAtMost(maxY)
            below - minY <= maxY - above -> x to maxY
            else -> x to minY
        }
        panel.translationX = px.toFloat()
        panel.translationY = py.toFloat()
    }

    // ------------------------------------------------------------------
    // 刷新
    // ------------------------------------------------------------------
    fun refresh() {
        if (!attached) return
        main.post {
            if (!attached) return@post
            try {
                val running = BridgeState.running
                val tripped = BridgeState.tripped
                val busy = BridgeState.busy
                ball.setState(when {
                    tripped -> BallState.TRIPPED
                    busy -> BallState.BUSY
                    running && BridgeState.gameConnected -> BallState.RUNNING
                    !BridgeState.gameConnected -> BallState.WAITING
                    else -> BallState.PAUSED
                })
                if (!panelVisible) return@post
                styleStatus(running, tripped)
                toggleButton.text = if (running) "暂停自动巡检" else "开始自动巡检"

                renderState()

                diagText.text = BridgeState.diagLine()

                syncSwitches()
                renderLogs()
            } catch (t: Throwable) {
            }
        }
    }

    private fun renderState() {
        val now = System.currentTimeMillis()
        val running = BridgeState.running
        val target = if (running) BridgeState.nextRunAt else BridgeState.nextHarvestAt
        val reason = if (running) BridgeState.nextRunReason else BridgeState.nextHarvestReason
        stateText.text = buildString {
            append(when {
                BridgeState.tripped -> "自动巡检：已熔断"
                running -> "自动巡检：运行中"
                else -> "自动巡检：已暂停"
            })
            if (BridgeState.busy) append("（执行中…）")
            if (target > now || (running && target > 0L)) {
                append(if (running) "\n下次：" else "\n预计可收：")
                append(clock.format(Date(target))).append("（")
                if (target > now) append("剩 ").append(formatRemain(target - now)) else append("已到点")
                if (reason.isNotEmpty()) append(" · ").append(reason)
                append("）")
            } else if (running && !BridgeState.busy) {
                append("\n下次：等待网络恢复")
            }
            if (running && BridgeState.nextHarvestAt > now) {
                append("\n预计可收：").append(clock.format(Date(BridgeState.nextHarvestAt)))
                if (BridgeState.nextHarvestReason.isNotEmpty()) append(" · ").append(BridgeState.nextHarvestReason)
            }
            append("\n最近：").append(BridgeState.lastSummary.ifEmpty { "暂无记录" })
            append("\n更新：").append(if (BridgeState.lastUpdateAt > 0) timeAgo(BridgeState.lastUpdateAt) else "等待游戏内脚本上报")
        }
    }

    private fun formatRemain(ms: Long): String {
        val s = (ms + 999L) / 1000L
        return when {
            s >= 86400 -> "${s / 86400}天${s % 86400 / 3600}小时"
            s >= 3600 -> "${s / 3600}小时${s % 3600 / 60}分"
            s >= 60 -> "${s / 60}分${s % 60}秒"
            else -> "${s}秒"
        }
    }

    private fun syncSwitches() {
        val c = GameHooks.currentConfig()
        swSmartSchedule.setCheckedSilently(c.smartSchedule)
        swNotifyOnHarvest.setCheckedSilently(c.notifyOnHarvest)
        swAutoRefreshUi.setCheckedSilently(c.autoRefreshUi)
        swFarmHarvest.setCheckedSilently(c.harvest && c.plant && c.removeDead)
        swFarmCare.setCheckedSilently(c.care)
        swFarmTask.setCheckedSilently(c.farmDailyTask)
        swPetTravel.setCheckedSilently(c.farmPetTravel)
        swRanch.setCheckedSilently(c.ranchHarvest || c.ranchPlace || c.ranchFeed || c.ranchCleanStroke)
        swRanchUpgrade.setCheckedSilently(c.ranchUpgrade)
        swRanchTask.setCheckedSilently(c.ranchDailyTask)
        swRareShop.setCheckedSilently(c.rareShop)
        swAutoActivity.setCheckedSilently(c.autoActivity)
        swClaimMail.setCheckedSilently(c.claimMail)
        swFriendSteal.setCheckedSilently(c.friendSteal)
        swWelfare.setCheckedSilently(c.mallDailyFree || c.dailyShare || c.mysteryShop)
    }

    private fun styleStatus(running: Boolean, tripped: Boolean) {
        val tone = when {
            tripped -> "已熔断"
            running -> "运行中"
            else -> "已暂停"
        }
        if (tone != statusTone) {
            statusTone = tone
            val (ink, soft, edge) = when {
                tripped -> Triple(palette.danger, palette.dangerSoft, withAlpha(palette.danger, 100))
                running -> Triple(palette.mintInk, palette.mintSoft, withAlpha(palette.mint, 110))
                else -> Triple(palette.accentInk, palette.accentSoft, palette.roseBorder)
            }
            statusPill.text = tone
            statusPill.setTextColor(ink)
            statusPill.background = PillDrawable(palette, soft, edge)
        }
        if (running != stopButtonStyled) {
            stopButtonStyled = running
            toggleButton.background = GlassButtonDrawable(palette, 11, running,
                if (running) palette.dangerSoft else palette.accentSoft)
            toggleButton.setTextColor(if (running) palette.danger else palette.accentInk)
        }
    }

    private fun renderLogs() {
        val logs = LogBus.snapshot()
        if (logs == shownLogs) return
        shownLogs = logs
        if (logs.isEmpty()) {
            logText.text = "（暂无日志）"
            return
        }
        val sb = SpannableStringBuilder()
        fun add(value: CharSequence, color: Int) {
            val start = sb.length
            sb.append(value)
            sb.setSpan(ForegroundColorSpan(color), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        for ((i, entry) in logs.withIndex()) {
            if (i > 0) sb.append('\n')
            add(entry.time, palette.textTertiary)
            val (prefix, ink) = when (entry.level) {
                "error" -> " [错误] " to palette.danger
                "warn" -> " [警告] " to palette.warn
                else -> " [信息] " to palette.textSecondary
            }
            add(prefix + entry.msg, ink)
        }
        logText.text = sb
        val scroller = logScroll
        val output = logText
        // Scroll only the log well; fullScroll() could shift focus and jump the outer panel.
        scroller.post { scroller.scrollTo(0, output.height) }
    }

    private fun timeAgo(ts: Long): String {
        val d = (System.currentTimeMillis() - ts) / 1000
        return when {
            d < 2 -> "刚刚"
            d < 60 -> "${d}秒前"
            d < 3600 -> "${d / 60}分钟前"
            else -> "${d / 3600}小时前"
        }
    }

    // ------------------------------------------------------------------
    // 悬浮球（自绘，避免任何资源依赖）
    // ------------------------------------------------------------------
    private enum class BallState(val description: String, val dot: Int) {
        RUNNING("运行中", 0xFF328765.toInt()),
        BUSY("执行中", 0xFFE5A94C.toInt()),
        TRIPPED("已熔断", 0xFFD6456B.toInt()),
        WAITING("等待游戏会话", 0xFF799486.toInt()),
        PAUSED("已暂停", 0xFF628A77.toInt())
    }

    private class BallView(activity: Activity, private var palette: PorcelainPalette) : View(activity) {
        private var state = BallState.WAITING
        private val face = Paint(Paint.ANTI_ALIAS_FLAG)
        private val glyph = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        private val silhouette = Path()
        private val crescent = Path()
        private val inner = RectF()
        private var shadow: Shader? = null
        private var glass: Shader? = null
        private var rim: Shader? = null
        private var specular: Shader? = null
        private var caustic: Shader? = null
        private var bottomReflection: Shader? = null
        private var radius = 0f

        init {
            isFocusable = true
            contentDescription = "农牧场控制球 · ${state.description}"
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    val inset = palette.dp(4)
                    if (view.width <= inset * 2 || view.height <= inset * 2) return
                    outline.setOval(inset, inset, view.width - inset, view.height - inset)
                    outline.alpha = 0.4f
                }
            }
            liftGlass(palette, 10)
        }

        fun restyle(palette: PorcelainPalette) {
            this.palette = palette
            liftGlass(palette, 10)
            prepare(width, height)
            invalidateOutline()
            invalidate()
        }

        fun setState(state: BallState) {
            if (this.state == state) return
            this.state = state
            contentDescription = "农牧场控制球 · ${state.description}"
            invalidate()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = prepare(w, h)

        private fun prepare(w: Int, h: Int) {
            if (w <= 0 || h <= 0) {
                glass = null
                return
            }
            val x = w / 2f
            val y = h / 2f
            val r = minOf(x, y) * 0.85f
            radius = r
            silhouette.rewind()
            silhouette.moveTo(x + r * 0.12f, y - r)
            silhouette.cubicTo(x + r * 0.73f, y - r, x + r, y - r * 0.42f, x + r, y + r * 0.06f)
            silhouette.cubicTo(x + r, y + r * 0.68f, x + r * 0.58f, y + r, x, y + r)
            silhouette.cubicTo(x - r * 0.63f, y + r, x - r, y + r * 0.59f, x - r, y + r * 0.08f)
            silhouette.cubicTo(x - r, y - r * 0.49f, x - r * 0.43f, y - r, x + r * 0.12f, y - r)
            silhouette.close()
            crescent.rewind()
            crescent.moveTo(x - r * 0.86f, y - r * 0.11f)
            crescent.cubicTo(x - r * 0.69f, y - r * 0.81f, x + r * 0.18f, y - r * 1.02f, x + r * 0.64f, y - r * 0.64f)
            crescent.cubicTo(x + r * 0.13f, y - r * 0.83f, x - r * 0.53f, y - r * 0.65f, x - r * 0.86f, y - r * 0.11f)
            crescent.close()
            shadow = RadialGradient(x, y + palette.px(1.5f), minOf(x, y),
                intArrayOf(palette.ballShadow, palette.ballShadow, withAlpha(palette.ballShadow, 0)),
                floatArrayOf(0f, 0.71f, 1f), Shader.TileMode.CLAMP)
            glass = LinearGradient(x - r, y - r, x + r, y + r, intArrayOf(palette.ballTop,
                palette.tone(0x83FFF9F7, 0x9B47323F), palette.ballBot), floatArrayOf(0f, 0.50f, 1f), Shader.TileMode.CLAMP)
            rim = LinearGradient(x - r, y - r, x + r, y + r,
                intArrayOf(palette.tone(0xFFFFFFFF, 0xD9FFF6FC), palette.roseBorder, palette.ballRing),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
            specular = LinearGradient(x, y - r, x - r * 0.55f, y - r * 0.16f,
                palette.tone(0xFFFFFFFF, 0xE8FFF6FC), 0x16FFFFFF, Shader.TileMode.CLAMP)
            caustic = RadialGradient(x + r * 0.31f, y + r * 0.82f, r * 0.78f,
                palette.tone(0xAAFFE9BD, 0x6AFFDEAA), 0x00FFE9BD, Shader.TileMode.CLAMP)
            inner.set(x - r * 0.85f, y - r * 0.85f, x + r * 0.85f, y + r * 0.85f)
            bottomReflection = LinearGradient(x - r * 0.65f, y, x + r * 0.52f, y + r,
                0x00FFF1D9, palette.tone(0xF2FFF8EB, 0x9DFFE2BB), Shader.TileMode.CLAMP)
            glyph.textSize = palette.px(23f)
        }

        override fun onDraw(canvas: Canvas) {
            val x = width / 2f
            val y = height / 2f
            val fill = glass ?: return
            face.style = Paint.Style.FILL
            face.color = Color.WHITE
            val depth = canvas.save()
            canvas.clipOutPath(silhouette)
            face.shader = shadow
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), face)
            canvas.restoreToCount(depth)
            face.shader = fill
            canvas.drawPath(silhouette, face)
            val clip = canvas.save()
            canvas.clipPath(silhouette)
            face.shader = caustic
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), face)
            face.shader = specular
            canvas.drawPath(crescent, face)
            canvas.restoreToCount(clip)
            face.style = Paint.Style.STROKE
            face.strokeWidth = palette.px(1.25f)
            face.strokeCap = Paint.Cap.ROUND
            face.shader = rim
            canvas.drawPath(silhouette, face)
            face.strokeWidth = palette.px(1.1f)
            face.shader = bottomReflection
            canvas.drawArc(inner, 22f, 109f, false, face)
            face.shader = null
            face.style = Paint.Style.FILL

            val baseline = y - (glyph.ascent() + glyph.descent()) / 2f
            glyph.color = palette.tone(0xB0FFFFFF, 0xBA21151D)
            canvas.drawText("农", x, baseline + palette.px(0.75f), glyph)
            glyph.color = palette.textPrimary
            canvas.drawText("农", x, baseline, glyph)

            val dotX = x + radius * 0.61f
            val dotY = y - radius * 0.58f
            face.color = palette.tone(0xEFFFF9F1, 0xCCFFEADB)
            canvas.drawCircle(dotX, dotY, palette.px(3.8f), face)
            face.color = state.dot
            canvas.drawCircle(dotX, dotY, palette.px(2.75f), face)
            face.color = 0xBFFFFFFF.toInt()
            canvas.drawCircle(dotX - palette.px(0.6f), dotY - palette.px(0.7f), palette.px(0.75f), face)
        }
    }
}
