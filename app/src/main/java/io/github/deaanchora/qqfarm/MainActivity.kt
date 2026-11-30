package io.github.deaanchora.qqfarm

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.text.DateFormat
import java.util.Date

/**
 * 模块主界面：配置全部自动化选项并写入 SharedPreferences。
 * 说明：配置写入后需在 LSPosed 中确保作用域包含「QQ」；重启 QQ 后生效。
 */
class MainActivity : Activity() {

    private lateinit var palette: PorcelainPalette
    private lateinit var statusText: TextView
    private lateinit var swEnabled: Switch
    private lateinit var swSmartSchedule: Switch
    private lateinit var swNotifyOnHarvest: Switch
    private lateinit var swExcludeFromRecents: Switch
    private lateinit var swAutoRefreshUi: Switch
    private lateinit var tvInterval: TextView
    private lateinit var sbInterval: SeekBar

    private lateinit var swHarvest: Switch
    private lateinit var swRemoveDead: Switch
    private lateinit var swCare: Switch
    private lateinit var swPlant: Switch
    private lateinit var swSell: Switch
    private lateinit var swFarmTask: Switch

    private lateinit var spStrategy: Spinner
    private lateinit var etSeedId: EditText

    private lateinit var swRanchHarvest: Switch
    private lateinit var swRanchPlace: Switch
    private lateinit var swRanchFeed: Switch
    private lateinit var swRanchClean: Switch
    private lateinit var swRanchTask: Switch
    private lateinit var swMallDailyFree: Switch
    private lateinit var swDailyShare: Switch
    private lateinit var swMysteryShop: Switch

    private lateinit var etDelayMin: EditText
    private lateinit var etDelayMax: EditText
    private lateinit var etErrorThreshold: EditText

    private lateinit var btnSave: Button
    private lateinit var btnReset: Button
    private lateinit var tvFooter: TextView

    private companion object {
        const val REQUEST_POST_NOTIFICATIONS = 101
    }

    private val strategyKeys = arrayOf("bag", "buy", "fixed")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        palette = porcelainPalette(this)
        bindViews()
        styleSettings()
        val cfg = ConfigStore.loadInApp(this)
        loadConfig(cfg)
        setupListeners()
        applyExcludeFromRecents(cfg.excludeFromRecents)
    }

    override fun onResume() {
        super.onResume()
        try {
            HarvestNotifier.rearmIfPending(this)
        } catch (e: RuntimeException) {
            Log.w(C.TAG, "Unable to restore harvest reminder", e)
        }
        applyExcludeFromRecents(ConfigStore.loadInApp(this).excludeFromRecents)
        updateStatusCard()
    }

    private fun applyExcludeFromRecents(exclude: Boolean) {
        try {
            getSystemService(ActivityManager::class.java)?.appTasks?.forEach { task ->
                task.setExcludeFromRecents(exclude)
            }
        } catch (e: RuntimeException) {
            Log.w(C.TAG, "Unable to update recent tasks", e)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_POST_NOTIFICATIONS) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                postTestNotification()
            } else {
                Toast.makeText(this, R.string.notify_permission_missing, Toast.LENGTH_LONG).show()
            }
        }
        updateStatusCard()
    }

    private fun bindViews() {
        statusText = findViewById(R.id.statusText)
        swEnabled = findViewById(R.id.swEnabled)
        swSmartSchedule = findViewById(R.id.swSmartSchedule)
        swNotifyOnHarvest = findViewById(R.id.swNotifyOnHarvest)
        swExcludeFromRecents = findViewById(R.id.swExcludeFromRecents)
        swAutoRefreshUi = findViewById(R.id.swAutoRefreshUi)
        tvInterval = findViewById(R.id.tvInterval)
        sbInterval = findViewById(R.id.sbInterval)
        swHarvest = findViewById(R.id.swHarvest)
        swRemoveDead = findViewById(R.id.swRemoveDead)
        swCare = findViewById(R.id.swCare)
        swPlant = findViewById(R.id.swPlant)
        swSell = findViewById(R.id.swSell)
        swFarmTask = findViewById(R.id.swFarmTask)
        spStrategy = findViewById(R.id.spStrategy)
        etSeedId = findViewById(R.id.etSeedId)
        swRanchHarvest = findViewById(R.id.swRanchHarvest)
        swRanchPlace = findViewById(R.id.swRanchPlace)
        swRanchFeed = findViewById(R.id.swRanchFeed)
        swRanchClean = findViewById(R.id.swRanchClean)
        swRanchTask = findViewById(R.id.swRanchTask)
        swMallDailyFree = findViewById(R.id.swMallDailyFree)
        swDailyShare = findViewById(R.id.swDailyShare)
        swMysteryShop = findViewById(R.id.swMysteryShop)
        etDelayMin = findViewById(R.id.etDelayMin)
        etDelayMax = findViewById(R.id.etDelayMax)
        etErrorThreshold = findViewById(R.id.etErrorThreshold)
        btnSave = findViewById(R.id.btnSave)
        btnReset = findViewById(R.id.btnReset)
        tvFooter = findViewById(R.id.tvFooter)

        val entries = resources.getStringArray(R.array.plant_strategy_entries)
        spStrategy.adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, entries) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                strategyLabel(position, convertView, false)

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View =
                strategyLabel(position, convertView, true)

            private fun strategyLabel(position: Int, recycled: View?, dropdown: Boolean): TextView =
                (recycled as? TextView ?: TextView(this@MainActivity)).apply {
                    text = getItem(position)
                    textSize = 14f
                    minHeight = palette.dp(44)
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPaddingRelative(palette.dp(if (dropdown) 12 else 0), palette.dp(8), palette.dp(6), palette.dp(8))
                    setTextColor(palette.textPrimary)
                }
        }
    }

    @Suppress("DEPRECATION") // Explicit system bar colours and legacy edge-to-edge APIs.
    private fun styleSettings() {
        val root = findViewById<FrameLayout>(R.id.settingsRoot)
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

        val scroll = findViewById<ScrollView>(R.id.settingsScroll)
        val content = findViewById<View>(R.id.settingsContent)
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

        fun decorate(view: View) {
            when (view.tag) {
                "heroCard", "glassCard" -> {
                    val padding = intArrayOf(view.paddingStart, view.paddingTop, view.paddingEnd, view.paddingBottom)
                    val hero = view.tag == "heroCard"
                    view.background = GlassCardDrawable(palette, if (hero) 22 else 18)
                    view.setPaddingRelative(padding[0], padding[1], padding[2], padding[3])
                }
                "primary" -> (view as TextView).setTextColor(palette.textPrimary)
                "secondary" -> (view as TextView).setTextColor(palette.textSecondary)
                "tertiary" -> (view as TextView).setTextColor(palette.textTertiary)
                "divider" -> view.setBackgroundColor(palette.divider)
            }
            when (view) {
                is Switch -> {
                    view.setTextColor(palette.textPrimary)
                    view.thumbTintList = null
                    view.trackTintList = null
                    view.thumbDrawable = RoseSwitchThumbDrawable(palette)
                    view.trackDrawable = RoseSwitchTrackDrawable(palette)
                    view.switchMinWidth = palette.dp(44)
                    view.switchPadding = palette.dp(10)
                    view.splitTrack = false
                }
                is EditText -> {
                    view.backgroundTintList = null
                    view.background = InputBoxDrawable(palette, 11)
                    view.setPaddingRelative(palette.dp(12), palette.dp(8), palette.dp(12), palette.dp(8))
                    view.setTextColor(palette.textPrimary)
                    view.setHintTextColor(palette.textTertiary)
                }
                is Button -> {
                    val primary = view.id == R.id.btnOpenFarm || view.id == R.id.btnSave
                    view.backgroundTintList = null
                    view.background = if (primary) PrimaryButtonDrawable(palette, 14) else GlassButtonDrawable(palette, 14)
                    view.stateListAnimator = null
                    view.letterSpacing = 0f
                    view.setPadding(palette.dp(6), 0, palette.dp(6), 0)
                    view.setTextColor(if (primary) palette.onPrimary else palette.accentInk)
                }
            }
            if (view is ViewGroup) for (i in 0 until view.childCount) decorate(view.getChildAt(i))
        }
        decorate(root)

        findViewById<TextView>(R.id.versionBadge).apply {
            text = "v${BuildConfig.VERSION_NAME}"
            background = PillDrawable(palette, palette.accentSoft, palette.roseBorder)
            setTextColor(palette.accentInk)
            setPaddingRelative(palette.dp(10), palette.dp(4), palette.dp(10), palette.dp(4))
        }
        statusText.setPaddingRelative(palette.dp(12), palette.dp(5), palette.dp(12), palette.dp(5))
        sbInterval.apply {
            progressTintList = null
            progressBackgroundTintList = null
            thumbTintList = null
            progressDrawable = RoseSeekBarDrawable(palette)
            thumb = RoseSeekBarThumbDrawable(palette)
            thumbOffset = palette.dp(10)
            splitTrack = false
            setPaddingRelative(palette.dp(10), 0, palette.dp(10), 0)
        }
        spStrategy.apply {
            backgroundTintList = null
            val field = InputBoxDrawable(palette, 11)
            background = object : android.graphics.drawable.LayerDrawable(arrayOf<Drawable>(field)) {
                private val arrow = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    color = palette.accentInk
                    strokeWidth = palette.px(1.5f)
                    strokeCap = android.graphics.Paint.Cap.ROUND
                }
                override fun draw(canvas: android.graphics.Canvas) {
                    super.draw(canvas)
                    val x = if (layoutDirection == View.LAYOUT_DIRECTION_RTL) bounds.left + palette.px(14f)
                        else bounds.right - palette.px(14f)
                    val y = bounds.exactCenterY()
                    val size = palette.px(4f)
                    canvas.drawLine(x - size, y - size / 2, x, y + size / 2, arrow)
                    canvas.drawLine(x, y + size / 2, x + size, y - size / 2, arrow)
                }
            }
            setPaddingRelative(palette.dp(12), 0, palette.dp(26), 0)
            setPopupBackgroundDrawable(InputPopupDrawable(palette, 11))
        }
    }

    private fun setupListeners() {
        sbInterval.max = 57 // 3..60
        sbInterval.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                updateIntervalLabel(progress + 3)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        findViewById<Button>(R.id.btnTestNotify).setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_POST_NOTIFICATIONS)
            } else {
                postTestNotification()
                updateStatusCard()
            }
        }
        findViewById<Button>(R.id.btnOpenFarm).setOnClickListener {
            try {
                val launch = HarvestNotifier.buildFarmLaunchIntent(this)
                startActivity(launch)
                if (launch.component?.packageName == packageName) {
                    Toast.makeText(this, R.string.open_farm_failed, Toast.LENGTH_SHORT).show()
                }
            } catch (_: RuntimeException) {
                Toast.makeText(this, R.string.open_farm_failed, Toast.LENGTH_SHORT).show()
            }
        }

        swExcludeFromRecents.setOnCheckedChangeListener { _, checked ->
            ConfigStore.saveExcludeFromRecents(this, checked)
            applyExcludeFromRecents(checked)
        }

        btnSave.setOnClickListener {
            val cfg = collectConfig()
            if (cfg == null) {
                Toast.makeText(this, "请检查填写的数字项", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            ConfigStore.saveFromApp(this, cfg)
            applyExcludeFromRecents(cfg.excludeFromRecents)
            if (!cfg.notifyOnHarvest) HarvestNotifier.handleSync(this, false, 0L, "", 0L, 0L)
            Toast.makeText(this, "已保存。请强制停止 QQ 后重新打开《QQ经典农场》", Toast.LENGTH_LONG).show()
            updateStatusCard()
        }

        btnReset.setOnClickListener {
            val cfg = FarmConfig()
            ConfigStore.saveFromApp(this, cfg)
            loadConfig(cfg)
            applyExcludeFromRecents(cfg.excludeFromRecents)
            updateStatusCard()
            Toast.makeText(this, "已恢复默认设置", Toast.LENGTH_SHORT).show()
        }
    }

    private fun postTestNotification() {
        val message = if (HarvestNotifier.postHarvestNotification(this, "这是收获提醒测试", System.currentTimeMillis(), isTest = true)) {
            R.string.test_notify_sent
        } else {
            R.string.notify_permission_missing
        }
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun updateIntervalLabel(minute: Int) {
        tvInterval.text = "巡检间隔：$minute 分钟（±20% 随机抖动）"
    }

    private fun loadConfig(cfg: FarmConfig) {
        swEnabled.isChecked = cfg.enabled
        swSmartSchedule.isChecked = cfg.smartSchedule
        swNotifyOnHarvest.isChecked = cfg.notifyOnHarvest
        swExcludeFromRecents.isChecked = cfg.excludeFromRecents
        swAutoRefreshUi.isChecked = cfg.autoRefreshUi
        val interval = cfg.intervalMin.coerceIn(3, 60)
        sbInterval.progress = interval - 3
        updateIntervalLabel(interval)

        swHarvest.isChecked = cfg.harvest
        swRemoveDead.isChecked = cfg.removeDead
        swCare.isChecked = cfg.care
        swPlant.isChecked = cfg.plant
        swSell.isChecked = cfg.sell
        swFarmTask.isChecked = cfg.farmDailyTask

        spStrategy.setSelection(strategyKeys.indexOf(cfg.plantStrategy).coerceAtLeast(0))
        etSeedId.setText(if (cfg.seedId > 0) cfg.seedId.toString() else "")

        swRanchHarvest.isChecked = cfg.ranchHarvest
        swRanchPlace.isChecked = cfg.ranchPlace
        swRanchFeed.isChecked = cfg.ranchFeed
        swRanchClean.isChecked = cfg.ranchCleanStroke
        swRanchTask.isChecked = cfg.ranchDailyTask
        swMallDailyFree.isChecked = cfg.mallDailyFree
        swDailyShare.isChecked = cfg.dailyShare
        swMysteryShop.isChecked = cfg.mysteryShop

        etDelayMin.setText(cfg.delayMin.toString())
        etDelayMax.setText(cfg.delayMax.toString())
        etErrorThreshold.setText(cfg.errorThreshold.toString())
    }

    private fun collectConfig(): FarmConfig? {
        val delayMin = etDelayMin.text.toString().trim().toIntOrNull() ?: return null
        val delayMax = etDelayMax.text.toString().trim().toIntOrNull() ?: return null
        val threshold = etErrorThreshold.text.toString().trim().toIntOrNull() ?: return null
        val seedText = etSeedId.text.toString().trim()
        val seedId = if (seedText.isEmpty()) 0L else (seedText.toLongOrNull() ?: 0L)
        val idx = spStrategy.selectedItemPosition.coerceIn(0, 2)

        return FarmConfig(
            enabled = swEnabled.isChecked,
            smartSchedule = swSmartSchedule.isChecked,
            notifyOnHarvest = swNotifyOnHarvest.isChecked,
            excludeFromRecents = swExcludeFromRecents.isChecked,
            autoRefreshUi = swAutoRefreshUi.isChecked,
            intervalMin = (sbInterval.progress + 3).coerceIn(3, 60),
            jitterPct = 20,
            harvest = swHarvest.isChecked,
            removeDead = swRemoveDead.isChecked,
            care = swCare.isChecked,
            plant = swPlant.isChecked,
            sell = swSell.isChecked,
            farmDailyTask = swFarmTask.isChecked,
            plantStrategy = strategyKeys[idx],
            seedId = seedId,
            ranchEnabled = swRanchHarvest.isChecked || swRanchPlace.isChecked || swRanchFeed.isChecked ||
                swRanchClean.isChecked || swRanchTask.isChecked,
            ranchHarvest = swRanchHarvest.isChecked,
            ranchPlace = swRanchPlace.isChecked,
            ranchFeed = swRanchFeed.isChecked,
            ranchCleanStroke = swRanchClean.isChecked,
            ranchDailyTask = swRanchTask.isChecked,
            mallDailyFree = swMallDailyFree.isChecked,
            dailyShare = swDailyShare.isChecked,
            mysteryShop = swMysteryShop.isChecked,
            delayMin = delayMin.coerceIn(0, 20000),
            delayMax = delayMax.coerceIn(0, 20000),
            errorThreshold = threshold.coerceIn(1, 50)
        ).let { if (it.delayMax < it.delayMin) it.copy(delayMax = it.delayMin) else it }
    }

    private fun updateStatusCard() {
        val snap = HarvestNotifier.readSnapshot(this)
        val permission = if (HarvestNotifier.hasNotificationPermission(this)) "允许" else "未授权或已关闭"
        val exact = if (HarvestNotifier.canScheduleExactAlarm(this)) "允许" else "未授权（提醒可能延迟）"
        val next = if (snap.pendingHarvestAt > 0L) {
            val at = maxOf(snap.pendingHarvestAt + HarvestNotifier.NOTIFY_LEAD_BUFFER_MS, snap.updatedAt + 1_000L)
            DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(at)) +
                if (snap.reason.isBlank()) "" else "（${snap.reason}）"
        } else "未预约"
        val activated = HarvestAlarmReceiver.hasGameSync(this) || snap.harvestAt > 0L || snap.lastNotifiedAt > 0L
        statusText.text = if (activated) "已激活 · 曾收到游戏上报" else "待激活 · 尚未收到游戏上报"
        statusText.setTextColor(if (activated) palette.mintInk else palette.warn)
        statusText.background = PillDrawable(
            palette,
            if (activated) palette.mintSoft else palette.warnSoft,
            withAlpha(if (activated) palette.mint else palette.warn, 110)
        )
        findViewById<TextView>(R.id.statusDetails).text = buildString {
            append("① 在 LSPosed 中启用本模块，并把作用域勾选为「QQ」；\n")
            append("② 保存配置后强停 QQ 再重新打开；\n")
            append("③ 进入《QQ经典农场》后左上角出现悬浮球即代表生效。\n")
            append("提示：游戏内悬浮面板也可即时修改开关。\n\n")
            append(getString(R.string.harvest_notify_status, if (snap.enabled) "开启" else "关闭", permission, exact, next))
        }
        tvFooter.text = "当前配置仅作用于你自己的农牧场（不收/不偷好友资源）。"
    }
}
