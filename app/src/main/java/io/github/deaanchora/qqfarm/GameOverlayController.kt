package io.github.deaanchora.qqfarm

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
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

    private val root = FrameLayout(activity)
    private val ball = BallView(activity)
    private val panel = LinearLayout(activity)

    private lateinit var stateText: TextView
    private lateinit var diagText: TextView
    private lateinit var logText: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var runButton: Button
    private lateinit var toggleButton: Button

    private lateinit var swSmartSchedule: ToggleRow
    private lateinit var swNotifyOnHarvest: ToggleRow
    private lateinit var swAutoRefreshUi: ToggleRow
    private lateinit var swFarmHarvest: ToggleRow
    private lateinit var swFarmCare: ToggleRow
    private lateinit var swFarmTask: ToggleRow
    private lateinit var swRanch: ToggleRow
    private lateinit var swRanchTask: ToggleRow
    private lateinit var swWelfare: ToggleRow

    private var panelVisible = false
    private var attached = false
    private var cfg: FarmConfig = FarmConfig()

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
        cfg = GameHooks.currentConfig()

        root.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        root.isClickable = false
        root.isFocusable = false
        // 抬高层级：游戏是 SurfaceView/GLSurfaceView 时也不会盖住控制球
        root.elevation = dp(32).toFloat()

        buildBall()
        buildPanel()

        root.addView(ball)
        root.addView(panel)
        panel.visibility = View.GONE

        decor.addView(root)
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

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), activity.resources.displayMetrics
    ).toInt()

    private fun roundBg(color: Int, radiusDp: Int, strokeColor: Int = 0, strokeDp: Int = 0): GradientDrawable {
        val d = GradientDrawable()
        d.shape = GradientDrawable.RECTANGLE
        d.cornerRadius = dp(radiusDp).toFloat()
        d.setColor(color)
        if (strokeColor != 0) d.setStroke(dp(strokeDp.coerceAtLeast(1)), strokeColor)
        return d
    }

    private fun buildBall() {
        val size = dp(56)
        ball.layoutParams = FrameLayout.LayoutParams(size, size).apply {
            gravity = Gravity.TOP or Gravity.START
            leftMargin = dp(12)
            topMargin = dp(140)
        }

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
                            lp.leftMargin = (startLeft + dx).coerceIn(0, maxOf(0, root.width - v.width))
                            lp.topMargin = (startTop + dy).coerceIn(0, maxOf(0, root.height - v.height))
                            v.layoutParams = lp
                            if (panelVisible) positionPanelBesideBall()
                        }
                        return true
                    }

                    MotionEvent.ACTION_UP -> {
                        if (!moved) togglePanel()
                        return true
                    }
                }
                return false
            }
        })
    }

    private fun buildPanel() {
        panel.orientation = LinearLayout.VERTICAL
        panel.background = roundBg(0xF2FFFFFF.toInt(), 14, 0x332E7D32, 1)
        panel.setPadding(dp(12), dp(10), dp(12), dp(10))
        panel.elevation = dp(8).toFloat()
        val width = dp(300)
        val lp = FrameLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.gravity = Gravity.TOP or Gravity.START
        lp.leftMargin = dp(12)
        lp.topMargin = dp(204)
        panel.layoutParams = lp
        panel.isClickable = true

        // 标题栏
        val header = LinearLayout(activity)
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL
        val title = TextView(activity)
        title.text = "QQ 农牧场助手"
        title.setTextColor(0xFF1B5E20.toInt())
        title.textSize = 15f
        title.setTypeface(null, android.graphics.Typeface.BOLD)
        val titleLp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        header.addView(title, titleLp)

        val close = TextView(activity)
        close.text = "✕"
        close.textSize = 16f
        close.setTextColor(0xFF6B7269.toInt())
        close.setPadding(dp(8), dp(2), dp(4), dp(2))
        close.setOnClickListener { togglePanel(false) }
        header.addView(close)
        panel.addView(header)

        // 状态
        stateText = TextView(activity)
        stateText.textSize = 12f
        stateText.setTextColor(0xFF37474F.toInt())
        stateText.setPadding(0, dp(6), 0, dp(6))
        panel.addView(stateText)

        // 操作按钮
        val actions = LinearLayout(activity)
        actions.orientation = LinearLayout.HORIZONTAL
        runButton = Button(activity)
        runButton.text = "立即运行一次"
        runButton.textSize = 12f
        runButton.setOnClickListener {
            ScriptBridge.requestRunOnce()
            LogBus.add("info", "已请求立即执行一次巡检")
        }
        toggleButton = Button(activity)
        toggleButton.textSize = 12f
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
        actions.addView(runButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        actions.addView(toggleButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        panel.addView(actions)

        // 快捷开关
        swSmartSchedule = addSwitch("定时：按成熟时间自动执行") { checked ->
            val c = GameHooks.currentConfig()
            c.smartSchedule = checked
            GameHooks.saveAndPush(c)
        }
        swNotifyOnHarvest = addSwitch("通知：成熟时发系统通知提醒") { checked ->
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
        swFarmHarvest = addSwitch("农场：自动收菜/铲枯/补种") { checked ->
            val c = GameHooks.currentConfig()
            c.harvest = checked
            c.removeDead = checked
            c.plant = checked
            GameHooks.saveAndPush(c)
        }
        swFarmCare = addSwitch("农场：浇水/除草/捉虫") { checked ->
            val c = GameHooks.currentConfig(); c.care = checked; GameHooks.saveAndPush(c)
        }
        swFarmTask = addSwitch("农场：每日任务与宝箱") { checked ->
            val c = GameHooks.currentConfig(); c.farmDailyTask = checked; GameHooks.saveAndPush(c)
        }
        swRanch = addSwitch("牧场：收获/补养/添草/清扫") { checked ->
            val c = GameHooks.currentConfig()
            c.ranchHarvest = checked
            c.ranchPlace = checked
            c.ranchFeed = checked
            c.ranchCleanStroke = checked
            c.ranchEnabled = checked || c.ranchDailyTask
            GameHooks.saveAndPush(c)
        }
        swRanchTask = addSwitch("牧场：每日任务") { checked ->
            val c = GameHooks.currentConfig()
            c.ranchDailyTask = checked
            c.ranchEnabled = checked || c.ranchHarvest || c.ranchPlace || c.ranchFeed || c.ranchCleanStroke
            GameHooks.saveAndPush(c)
        }

        swWelfare = addSwitch("福利：商城每日/首分/神秘商人") { checked ->
            val c = GameHooks.currentConfig()
            c.mallDailyFree = checked
            c.dailyShare = checked
            c.mysteryShop = checked
            GameHooks.saveAndPush(c)
        }

        // 诊断
        diagText = TextView(activity)
        diagText.textSize = 11f
        diagText.setTextColor(0xFF455A64.toInt())
        diagText.setPadding(0, dp(6), 0, dp(4))
        diagText.typeface = android.graphics.Typeface.MONOSPACE
        panel.addView(diagText)

        val diagBtn = Button(activity)
        diagBtn.text = "刷新诊断"
        diagBtn.textSize = 11f
        diagBtn.setOnClickListener {
            ScriptBridge.requestDiag()
            main.postDelayed({ refresh() }, 300)
        }
        panel.addView(diagBtn, LinearLayout.LayoutParams(GroupLayoutParamsWrap, GroupLayoutParamsWrap))

        // 日志
        logScroll = ScrollView(activity)
        logText = TextView(activity)
        logText.textSize = 10.5f
        logText.setTextColor(0xFF37474F.toInt())
        logText.typeface = android.graphics.Typeface.MONOSPACE
        logScroll.addView(logText)
        val lsLp = LinearLayout.LayoutParams(GroupLayoutParamsMatch, dp(120))
        lsLp.topMargin = dp(4)
        panel.addView(logScroll, lsLp)
    }

    private val GroupLayoutParamsWrap = ViewGroup.LayoutParams.WRAP_CONTENT
    private val GroupLayoutParamsMatch = ViewGroup.LayoutParams.MATCH_PARENT

    private fun addSwitch(text: String, onChange: (Boolean) -> Unit): ToggleRow {
        val row = ToggleRow(text, onChange)
        panel.addView(row, LinearLayout.LayoutParams(GroupLayoutParamsMatch, GroupLayoutParamsWrap))
        return row
    }

    private inner class ToggleRow(text: String, private val onChange: (Boolean) -> Unit) : LinearLayout(activity) {
        private val offColor = 0xFFC5CFC4.toInt()
        private val onColor = 0xFF2E7D32.toInt()
        private val capsule = roundBg(offColor, 10)
        private val thumb = View(activity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
            }
        }
        private var checked = false

        var isChecked: Boolean
            get() = checked
            set(value) {
                if (checked == value) return
                setCheckedSilently(value)
                onChange(value)
            }

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
            isFocusable = true
            contentDescription = text

            val track = FrameLayout(activity).apply { background = capsule }
            track.addView(thumb, FrameLayout.LayoutParams(dp(16), dp(16)).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                marginStart = dp(2)
                marginEnd = dp(2)
            })
            addView(track, LinearLayout.LayoutParams(dp(36), dp(20)))
            val label = TextView(activity).apply {
                this.text = text
                textSize = 13f
                setTextColor(0xFF2B332A.toInt())
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            addView(label, LinearLayout.LayoutParams(0, GroupLayoutParamsWrap, 1f).apply {
                marginStart = dp(8)
            })
            setOnClickListener { isChecked = !isChecked }
        }

        fun setCheckedSilently(v: Boolean) {
            if (checked == v) return
            checked = v
            capsule.setColor(if (v) onColor else offColor)
            val lp = thumb.layoutParams as FrameLayout.LayoutParams
            lp.gravity = (if (v) Gravity.END else Gravity.START) or Gravity.CENTER_VERTICAL
            thumb.layoutParams = lp
        }

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.className = "android.widget.Switch"
            info.isCheckable = true
            info.isChecked = checked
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

    private fun positionPanelBesideBall() {
        val lp = panel.layoutParams as? FrameLayout.LayoutParams ?: return
        val ballLp = ball.layoutParams as? FrameLayout.LayoutParams ?: return
        val panelWidth = lp.width
        val leftSpace = ballLp.leftMargin
        lp.leftMargin = if (leftSpace > panelWidth + dp(24)) {
            ballLp.leftMargin - panelWidth - dp(8)
        } else {
            (ballLp.leftMargin + ball.width - dp(8)).coerceAtLeast(0)
        }
        lp.topMargin = ballLp.topMargin.coerceIn(0, maxOf(0, root.height - dp(120)))
        panel.layoutParams = lp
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
                ball.setState(running, BridgeState.busy)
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
            append(if (running) "自动巡检：运行中" else "自动巡检：已暂停")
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
        cfg = c
        swSmartSchedule.setCheckedSilently(c.smartSchedule)
        swNotifyOnHarvest.setCheckedSilently(c.notifyOnHarvest)
        swAutoRefreshUi.setCheckedSilently(c.autoRefreshUi)
        swFarmHarvest.setCheckedSilently(c.harvest && c.plant && c.removeDead)
        swFarmCare.setCheckedSilently(c.care)
        swFarmTask.setCheckedSilently(c.farmDailyTask)
        swRanch.setCheckedSilently(c.ranchHarvest || c.ranchPlace || c.ranchFeed || c.ranchCleanStroke)
        swRanchTask.setCheckedSilently(c.ranchDailyTask)
        swWelfare.setCheckedSilently(c.mallDailyFree || c.dailyShare || c.mysteryShop)
    }

    private fun renderLogs() {
        val logs = LogBus.snapshot()
        if (logs.isEmpty()) {
            logText.text = "（暂无日志）"
            return
        }
        val sb = StringBuilder()
        for (e in logs) {
            sb.append(e.time).append(' ')
            when (e.level) {
                "error" -> sb.append("[错误] ")
                "warn" -> sb.append("[警告] ")
                else -> sb.append("[信息] ")
            }
            sb.append(e.msg).append('\n')
        }
        logText.text = sb.toString().trimEnd()
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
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
    private class BallView(activity: Activity) : View(activity) {
        private var running = false
        private var busy = false
        private val bg = GradientDrawable()
        private val paintText = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val paintDot = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val paintRing = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)

        init {
            bg.shape = GradientDrawable.OVAL
            bg.setColor(0xCC2E7D32.toInt())
            bg.setStroke(2, 0x66FFFFFF)
            background = bg
            paintText.color = Color.WHITE
            paintText.textSize = 34f
            paintText.textAlign = android.graphics.Paint.Align.CENTER
            paintText.isFakeBoldText = true
            paintDot.style = android.graphics.Paint.Style.FILL
            paintRing.style = android.graphics.Paint.Style.STROKE
            paintRing.strokeWidth = 3f
            paintRing.color = 0xFFFFFFFF.toInt()
            isClickable = true
        }

        fun setState(running: Boolean, busy: Boolean) {
            if (this.running == running && this.busy == busy) return
            this.running = running
            this.busy = busy
            invalidate()
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            // 文字
            val fm = paintText.fontMetrics
            val baseline = height / 2f - (fm.ascent + fm.descent) / 2f - height * 0.06f
            canvas.drawText("农", cx, baseline, paintText)
            // 状态点
            val r = width * 0.11f
            val dx = width - r * 2.1f
            val dy = r * 1.6f
            paintDot.color = when {
                busy -> 0xFFFFB300.toInt()
                running -> 0xFF4CD964.toInt()
                else -> 0xFFB0BEC5.toInt()
            }
            canvas.drawCircle(dx, dy, r, paintRing)
            canvas.drawCircle(dx, dy, r, paintDot)
        }
    }
}
