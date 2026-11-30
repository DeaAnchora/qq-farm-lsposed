package io.github.deaanchora.qqfarm

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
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

        bindViews()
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

        val adapter = ArrayAdapter.createFromResource(
            this, R.array.plant_strategy_entries, android.R.layout.simple_spinner_item
        )
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spStrategy.adapter = adapter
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
        statusText.text = buildString {
            append("① 在 LSPosed 中启用本模块，并把作用域勾选为「QQ」；\n")
            append("② 保存配置后强停 QQ 再重新打开；\n")
            append("③ 进入《QQ经典农场》后左上角出现悬浮球即代表生效。\n")
            append("提示：游戏内悬浮面板也可即时修改开关。\n\n")
            append(getString(R.string.harvest_notify_status, if (snap.enabled) "开启" else "关闭", permission, exact, next))
        }
        tvFooter.text = "当前配置仅作用于你自己的农牧场（不收/不偷好友资源）。"
    }
}
