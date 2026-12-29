package io.github.deaanchora.qqfarm

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
    private lateinit var swCloudNotifyEnabled: Switch
    private lateinit var etCloudNotifyUrl: EditText
    private lateinit var etCloudNotifyToken: EditText
    private lateinit var tvCloudSchedule: TextView
    private lateinit var btnRefreshCloudSchedule: Button
    private lateinit var btnTestCloudNotify: Button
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
    private lateinit var swPetTravel: Switch

    private lateinit var spStrategy: Spinner
    private lateinit var etSeedId: EditText

    private lateinit var swRanchHarvest: Switch
    private lateinit var swRanchPlace: Switch
    private lateinit var swRanchFeed: Switch
    private lateinit var swRanchClean: Switch
    private lateinit var swRanchUpgrade: Switch
    private lateinit var swRanchTask: Switch
    private lateinit var swMallDailyFree: Switch
    private lateinit var swDailyShare: Switch
    private lateinit var swMysteryShop: Switch
    private lateinit var switchRareShop: Switch
    private lateinit var switchAutoActivity: Switch
    private lateinit var swClaimMail: Switch
    private lateinit var swFriendSteal: Switch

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
    private var cloudSchedule: CloudNotifyClient.CloudScheduleStatus? = null
    private var cloudScheduleLoading = false
    private var cloudScheduleRequestId = 0L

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
        syncComponents(ConfigStore.loadInApp(this))
        updateWindowStatus()
        if (!checkingRoot) {
            checkingRoot = true
            kotlin.concurrent.thread(name = "farm-root-check") {
                val granted = WindowLauncher.hasRootAccess()
                runOnUiThread {
                    checkingRoot = false
                    if (!isFinishing && !isDestroyed) {
                        rootAccess = granted
                        updateWindowStatus()
                    }
                }
            }
        }
        Freeform.restore(applicationContext)
        try {
            HarvestNotifier.rearmIfPending(this)
        } catch (e: RuntimeException) {
            Log.w(C.TAG, "Unable to restore harvest reminder", e)
        }
        val cfg = ConfigStore.loadInApp(this)
        applyExcludeFromRecents(cfg.excludeFromRecents)
        if (cfg.cloudNotifyEnabled) {
            refreshCloudSchedule(cfg.cloudNotifyUrl, cfg.cloudNotifyToken)
        } else {
            clearCloudScheduleState()
            updateStatusCard()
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
        swCloudNotifyEnabled = findViewById(R.id.swCloudNotifyEnabled)
        etCloudNotifyUrl = findViewById(R.id.etCloudNotifyUrl)
        etCloudNotifyToken = findViewById(R.id.etCloudNotifyToken)
        tvCloudSchedule = findViewById(R.id.tvCloudSchedule)
        btnRefreshCloudSchedule = findViewById(R.id.btnRefreshCloudSchedule)
        btnTestCloudNotify = findViewById(R.id.btnTestCloudNotify)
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
        swPetTravel = findViewById(R.id.swPetTravel)
        spStrategy = findViewById(R.id.spStrategy)
        etSeedId = findViewById(R.id.etSeedId)
        swRanchHarvest = findViewById(R.id.swRanchHarvest)
        swRanchPlace = findViewById(R.id.swRanchPlace)
        swRanchFeed = findViewById(R.id.swRanchFeed)
        swRanchClean = findViewById(R.id.swRanchClean) // ranch_clean_stroke: 自动清扫牧场
        swRanchUpgrade = findViewById(R.id.swRanchUpgrade)
        swRanchTask = findViewById(R.id.swRanchTask)
        swMallDailyFree = findViewById(R.id.swMallDailyFree)
        swDailyShare = findViewById(R.id.swDailyShare)
        swMysteryShop = findViewById(R.id.swMysteryShop)
        switchRareShop = findViewById(R.id.switchRareShop)
        switchAutoActivity = findViewById(R.id.switchAutoActivity)
        swClaimMail = findViewById(R.id.swClaimMail)
        swFriendSteal = findViewById(R.id.swFriendSteal)
        etDelayMin = findViewById(R.id.etDelayMin)
        etDelayMax = findViewById(R.id.etDelayMax)
        etErrorThreshold = findViewById(R.id.etErrorThreshold)
        btnSave = findViewById(R.id.btnSave)
        btnReset = findViewById(R.id.btnReset)
        tvFooter = findViewById(R.id.tvFooter)

        bindSpinner(spStrategy, R.array.plant_strategy_entries)
        bindSpinner(findViewById(R.id.ff_style), R.array.ff_style_entries)
        bindSpinner(findViewById(R.id.ff_corner), R.array.ff_corner_entries)
        bindSpinner(findViewById(R.id.ff_lock), R.array.ff_lock_entries)
    }

    private fun bindSpinner(spinner: Spinner, array: Int) {
        val entries = resources.getStringArray(array)
        spinner.adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, entries) {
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

    private fun styleSettings() {
        val root = findViewById<FrameLayout>(R.id.settingsRoot)
        stylePorcelainScroll(palette, root, findViewById<ScrollView>(R.id.settingsScroll), findViewById(R.id.settingsContent))

        root.decoratePorcelain(palette) { view ->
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
                    view.stylePorcelainButton(palette, primary = primary, pill = view.id == R.id.btnAbout)
                }
            }
        }

        findViewById<TextView>(R.id.versionBadge).stylePorcelainVersionBadge(palette)
        bindHiddenUnlock(R.id.versionBadge) { startActivity(android.content.Intent(this, AboutActivity::class.java)) }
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
        listOf(spStrategy, findViewById<Spinner>(R.id.ff_style), findViewById<Spinner>(R.id.ff_corner),
            findViewById<Spinner>(R.id.ff_lock)).forEach { styleSpinner(it) }
    }

    private fun styleSpinner(spinner: Spinner) {
        spinner.apply {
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

    private val styles = listOf("mini", "pin", "normal")
    private val corners = listOf(2, 1, 4, 3)
    private val policies = listOf("defer_unlock", "skip", "always")
    private val listenerComponent get() = ComponentName(this, HarvestNotificationListenerService::class.java)

    private fun syncComponents(cfg: FarmConfig) {
        fun change(name: ComponentName, state: Int) {
            if (packageManager.getComponentEnabledSetting(name) != state) {
                packageManager.setComponentEnabledSetting(name, state, PackageManager.DONT_KILL_APP)
            }
        }
        change(ComponentName(this, HarvestAlarmReceiver::class.java), PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
        change(listenerComponent, if (cfg.freeformListenNotifications) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
    }

    private var checkingRoot = false
    private var rootAccess: Boolean? = null

    private fun updateWindowStatus() {
        val listen = findViewById<Switch>(R.id.ff_listen).isChecked
        val granted = if (Build.VERSION.SDK_INT >= 27) {
            getSystemService(android.app.NotificationManager::class.java).isNotificationListenerAccessGranted(listenerComponent)
        } else {
            android.provider.Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
                .orEmpty().split(':').any { ComponentName.unflattenFromString(it) == listenerComponent }
        }
        findViewById<TextView>(R.id.headless_status).setText(when (rootAccess) {
            null -> R.string.headless_checking
            true -> R.string.headless_ready
            false -> R.string.headless_missing
        })
        findViewById<TextView>(R.id.ff_status).text = buildString {
            val hyper = WindowLauncher.isHyperOsOrMiui()
            append(getString(when {
                !hyper -> R.string.ff_no
                rootAccess == true -> R.string.ff_root_ready
                rootAccess == false -> R.string.ff_root_missing
                else -> R.string.ff_yes
            }))
            if (!hyper && rootAccess == true) append(getString(R.string.ff_other_root))
        }
        findViewById<TextView>(R.id.ff_listener_status).setText(when {
            !listen -> R.string.ff_listener_off
            granted -> R.string.ff_granted
            else -> R.string.ff_denied
        })
    }

    private fun setupListeners() {
        findViewById<Switch>(R.id.ff_listen).setOnCheckedChangeListener { _, _ -> updateWindowStatus() }
        findViewById<Button>(R.id.headless_test).setOnClickListener {
            kotlin.concurrent.thread(name = "farm-test-root") {
                val root = WindowLauncher.hasRootAccess()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (!root) Toast.makeText(this, R.string.headless_root, Toast.LENGTH_SHORT).show()
                    else if (!HeadlessPatrolService.start(this, null, "test")) {
                        Toast.makeText(this, R.string.headless_failed, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        findViewById<Button>(R.id.ff_test).setOnClickListener {
            startActivity(FarmLaunchProxyActivity.intent(this, "main_test").putExtra("extra_force_freeform", true))
        }
        findViewById<Button>(R.id.ff_settings).setOnClickListener {
            if (findViewById<Switch>(R.id.ff_listen).isChecked) {
                val cfg = ConfigStore.loadInApp(this).copy(freeformListenNotifications = true,
                    freeformListenPackage = findViewById<EditText>(R.id.ff_pkg).text.toString().trim())
                ConfigStore.saveFromApp(this, cfg)
                syncComponents(cfg)
            }
            runCatching { startActivity(Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
                .onFailure { Toast.makeText(this, R.string.ff_missing, Toast.LENGTH_SHORT).show() }
        }
        findViewById<Button>(R.id.btnAbout).setOnClickListener {
            startActivity(Intent(this, AboutActivity::class.java))
        }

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
                Freeform.cancelSession(this)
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

        btnRefreshCloudSchedule.setOnClickListener {
            refreshCloudSchedule(
                etCloudNotifyUrl.text.toString(),
                etCloudNotifyToken.text.toString().trim(),
                showToast = true
            )
        }
        btnTestCloudNotify.setOnClickListener { testCloudNotify() }

        btnSave.setOnClickListener {
            val cfg = collectConfig()
            if (cfg == null) {
                Toast.makeText(this, "请检查填写的数字项", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            saveConfig(cfg)
            applyExcludeFromRecents(cfg.excludeFromRecents)
            Toast.makeText(this, "已保存。请强制停止 QQ 后重新打开《QQ经典农场》", Toast.LENGTH_LONG).show()
            if (cfg.cloudNotifyEnabled) {
                refreshCloudSchedule(cfg.cloudNotifyUrl, cfg.cloudNotifyToken)
            } else {
                clearCloudScheduleState()
                updateStatusCard()
            }
        }

        btnReset.setOnClickListener {
            val cfg = FarmConfig()
            saveConfig(cfg)
            loadConfig(cfg)
            applyExcludeFromRecents(cfg.excludeFromRecents)
            clearCloudScheduleState()
            updateStatusCard()
            Toast.makeText(this, "已恢复默认设置", Toast.LENGTH_SHORT).show()
        }
    }

    private fun saveConfig(cfg: FarmConfig) {
        val previous = ConfigStore.loadInApp(this)
        ConfigStore.saveFromApp(this, cfg)
        if (!cfg.notifyOnHarvest) HarvestNotifier.handleSync(this, false, 0L, "", 0L, 0L)
        syncComponents(cfg)
        Freeform.restore(applicationContext)
        if (!cfg.cloudNotifyEnabled && previous.cloudNotifyEnabled) {
            CloudNotifyClient.cancelSavedPlan(previous.cloudNotifyUrl, previous.cloudNotifyToken)
        }
    }

    private fun testCloudNotify() {
        val url = etCloudNotifyUrl.text.toString()
        val token = etCloudNotifyToken.text.toString().trim()
        if (url.isBlank() || token.isBlank()) {
            Toast.makeText(this, R.string.cloud_notify_missing, Toast.LENGTH_SHORT).show()
            return
        }
        btnTestCloudNotify.isEnabled = false
        CloudNotifyClient.sendTestAsync(url, token) { result ->
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    btnTestCloudNotify.isEnabled = true
                    val message = if (result.success) getString(R.string.cloud_notify_test_success)
                        else getString(R.string.cloud_notify_test_failed, result.reason)
                    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                    if (result.success) refreshCloudSchedule(url, token)
                }
            }
        }
    }

    private fun clearCloudScheduleState() {
        cloudScheduleRequestId++
        cloudSchedule = null
        cloudScheduleLoading = false
        btnRefreshCloudSchedule.isEnabled = true
    }

    private fun refreshCloudSchedule(url: String, token: String, showToast: Boolean = false) {
        if (url.isBlank() || token.isBlank()) {
            clearCloudScheduleState()
            updateStatusCard()
            if (showToast) {
                Toast.makeText(this, R.string.cloud_notify_missing, Toast.LENGTH_SHORT).show()
            }
            return
        }
        val requestId = ++cloudScheduleRequestId
        cloudScheduleLoading = true
        btnRefreshCloudSchedule.isEnabled = false
        updateStatusCard()
        CloudNotifyClient.fetchScheduleAsync(url, token) { result ->
            runOnUiThread {
                if (isFinishing || isDestroyed || requestId != cloudScheduleRequestId) return@runOnUiThread
                cloudScheduleLoading = false
                cloudSchedule = result
                btnRefreshCloudSchedule.isEnabled = true
                updateStatusCard()
                if (showToast) {
                    val message = if (result.success) getString(R.string.cloud_notify_refresh_success)
                        else getString(R.string.cloud_notify_refresh_failed, result.error)
                    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun formatCloudMonthDayTime(epochMs: Long): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(epochMs))

    private fun formatCloudHourMinute(epochMs: Long): String =
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(epochMs))

    private fun formatCloudScheduleLines(status: CloudNotifyClient.CloudScheduleStatus): String {
        if (!status.success) return getString(R.string.cloud_notify_schedule_failed, status.error)
        return buildString {
            if (status.scheduled) {
                val displayAt = status.alarmAt.takeIf { it > 0L } ?: status.harvestAt
                append("云端预定：")
                append(formatCloudMonthDayTime(displayAt))
                if (status.reason.isNotBlank()) append("（${status.reason}）")
                val details = mutableListOf<String>()
                if (status.farmNextAt > 0L) details += "农场 ${formatCloudMonthDayTime(status.farmNextAt)}"
                if (status.ranchNextAt > 0L) details += "牧场 ${formatCloudMonthDayTime(status.ranchNextAt)}"
                if (status.updatedAt > 0L) details += "同步于 ${formatCloudHourMinute(status.updatedAt)}"
                if (details.isNotEmpty()) {
                    append('\n')
                    append(details.joinToString(" · "))
                }
            } else {
                append(getString(R.string.cloud_notify_schedule_none))
                if (status.lastNotifiedAt > 0L) {
                    append("\n上次推送：")
                    append(formatCloudMonthDayTime(status.lastNotifiedAt))
                }
            }
        }
    }

    private fun formatCloudStatusText(cfg: FarmConfig, allowUnsavedResult: Boolean): String {
        val cached = cloudSchedule
        if (!cfg.cloudNotifyEnabled) {
            if (allowUnsavedResult) {
                if (cloudScheduleLoading && cached == null) return getString(R.string.cloud_notify_status_loading)
                if (cached != null) return formatCloudScheduleLines(cached)
            }
            return getString(R.string.cloud_notify_status_off)
        }
        if (cfg.cloudNotifyUrl.isBlank() || cfg.cloudNotifyToken.isBlank()) {
            if (allowUnsavedResult) {
                if (cloudScheduleLoading && cached == null) return getString(R.string.cloud_notify_status_loading)
                if (cached != null) return formatCloudScheduleLines(cached)
            }
            return getString(R.string.cloud_notify_status_incomplete)
        }
        if (cloudScheduleLoading && cached == null) return getString(R.string.cloud_notify_status_loading)
        if (cached == null) return getString(R.string.cloud_notify_status_on)
        return formatCloudScheduleLines(cached)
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
        findViewById<Switch>(R.id.headless_click).isChecked = cfg.headlessOnClick
        findViewById<Switch>(R.id.headless_auto).isChecked = cfg.headlessOnAuto
        findViewById<Switch>(R.id.ff_click).isChecked = cfg.freeformOnClick
        findViewById<Switch>(R.id.ff_auto).isChecked = cfg.freeformAutoLaunch
        findViewById<Switch>(R.id.ff_close).isChecked = cfg.freeformAutoClose
        findViewById<Switch>(R.id.ff_listen).isChecked = cfg.freeformListenNotifications
        findViewById<Spinner>(R.id.ff_style).setSelection(styles.indexOf(cfg.freeformWindowStyle).coerceAtLeast(0))
        findViewById<Spinner>(R.id.ff_corner).setSelection(corners.indexOf(cfg.freeformCorner).coerceAtLeast(0))
        findViewById<Spinner>(R.id.ff_lock).setSelection(policies.indexOf(cfg.freeformLockPolicy).coerceAtLeast(0))
        findViewById<EditText>(R.id.ff_pkg).setText(cfg.freeformListenPackage)
        swCloudNotifyEnabled.isChecked = cfg.cloudNotifyEnabled
        etCloudNotifyUrl.setText(cfg.cloudNotifyUrl)
        etCloudNotifyToken.setText(cfg.cloudNotifyToken)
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
        swPetTravel.isChecked = cfg.farmPetTravel

        spStrategy.setSelection(strategyKeys.indexOf(cfg.plantStrategy).coerceAtLeast(0))
        etSeedId.setText(if (cfg.seedId > 0) cfg.seedId.toString() else "")

        swRanchHarvest.isChecked = cfg.ranchHarvest
        swRanchPlace.isChecked = cfg.ranchPlace
        swRanchFeed.isChecked = cfg.ranchFeed
        swRanchClean.isChecked = cfg.ranchCleanStroke
        swRanchUpgrade.isChecked = cfg.ranchUpgrade
        swRanchTask.isChecked = cfg.ranchDailyTask
        swMallDailyFree.isChecked = cfg.mallDailyFree
        swDailyShare.isChecked = cfg.dailyShare
        swMysteryShop.isChecked = cfg.mysteryShop
        switchRareShop.isChecked = cfg.rareShop
        switchAutoActivity.isChecked = cfg.autoActivity
        swClaimMail.isChecked = cfg.claimMail
        swFriendSteal.isChecked = cfg.friendSteal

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

        return ConfigStore.loadInApp(this).copy(
            enabled = swEnabled.isChecked,
            smartSchedule = swSmartSchedule.isChecked,
            notifyOnHarvest = swNotifyOnHarvest.isChecked,
            headlessOnClick = findViewById<Switch>(R.id.headless_click).isChecked,
            headlessOnAuto = findViewById<Switch>(R.id.headless_auto).isChecked,
            freeformOnClick = findViewById<Switch>(R.id.ff_click).isChecked,
            freeformAutoLaunch = findViewById<Switch>(R.id.ff_auto).isChecked,
            freeformAutoClose = findViewById<Switch>(R.id.ff_close).isChecked,
            freeformListenNotifications = findViewById<Switch>(R.id.ff_listen).isChecked,
            freeformWindowStyle = styles[findViewById<Spinner>(R.id.ff_style).selectedItemPosition],
            freeformCorner = corners[findViewById<Spinner>(R.id.ff_corner).selectedItemPosition],
            freeformLockPolicy = policies[findViewById<Spinner>(R.id.ff_lock).selectedItemPosition],
            freeformListenPackage = findViewById<EditText>(R.id.ff_pkg).text.toString().trim(),
            cloudNotifyEnabled = swCloudNotifyEnabled.isChecked,
            cloudNotifyUrl = etCloudNotifyUrl.text.toString(),
            cloudNotifyToken = etCloudNotifyToken.text.toString().trim(),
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
            farmPetTravel = swPetTravel.isChecked,
            plantStrategy = strategyKeys[idx],
            seedId = seedId,
            ranchEnabled = swRanchHarvest.isChecked || swRanchPlace.isChecked || swRanchFeed.isChecked ||
                swRanchClean.isChecked || swRanchUpgrade.isChecked || swRanchTask.isChecked,
            ranchHarvest = swRanchHarvest.isChecked,
            ranchPlace = swRanchPlace.isChecked,
            ranchFeed = swRanchFeed.isChecked,
            ranchCleanStroke = swRanchClean.isChecked,
            ranchUpgrade = swRanchUpgrade.isChecked,
            ranchDailyTask = swRanchTask.isChecked,
            mallDailyFree = swMallDailyFree.isChecked,
            dailyShare = swDailyShare.isChecked,
            mysteryShop = swMysteryShop.isChecked,
            rareShop = switchRareShop.isChecked,
            autoActivity = switchAutoActivity.isChecked,
            claimMail = swClaimMail.isChecked,
            friendSteal = swFriendSteal.isChecked,
            delayMin = delayMin.coerceIn(0, 20000),
            delayMax = delayMax.coerceIn(0, 20000),
            errorThreshold = threshold.coerceIn(1, 50)
        ).let { if (it.delayMax < it.delayMin) it.copy(delayMax = it.delayMin) else it }
    }

    private fun updateStatusCard() {
        val cfg = ConfigStore.loadInApp(this)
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
            append(getString(R.string.harvest_notify_status, if (cfg.notifyOnHarvest && snap.enabled) "开启" else "关闭", permission, exact, next))
            append('\n')
            append(formatCloudStatusText(cfg, allowUnsavedResult = false))
        }
        tvCloudSchedule.text = formatCloudStatusText(cfg, allowUnsavedResult = true)
        tvFooter.text = getString(R.string.scope_note)
    }
}
