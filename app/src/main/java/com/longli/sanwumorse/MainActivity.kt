package com.longli.sanwumorse

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.longli.sanwumorse.ble.LogFile
import com.longli.sanwumorse.ble.Protocol
import com.longli.sanwumorse.ble.TorchBleManager
import com.longli.sanwumorse.databinding.ActivityMainBinding
import com.longli.sanwumorse.databinding.DialogMorseSettingsBinding
import com.longli.sanwumorse.morse.MorsePreset
import com.longli.sanwumorse.morse.MorsePresetStore
import com.longli.sanwumorse.morse.MorseSettings
import com.longli.sanwumorse.morse.MorseSender
import com.longli.sanwumorse.ui.Glass
import com.longli.sanwumorse.ui.GlassArrayAdapter
import com.longli.sanwumorse.ui.WallpaperBackground
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 方案 B 测试工具主界面（单 Activity，内含两个页面）。
 *
 * 界面流程（用户 2026-12-08 01:35 定）：
 * 主页（扫描 / 连接 / 认证 / 手动验证）
 *   → “模式编辑”区点“摩斯码实时播放”
 *   → 播放页：输入莫斯数字码（0/1）→ 点“设置参数”进设置页 → 保存
 *   → 点“设置参数”旁边的“下发到设备”，按已保存的参数把莫斯码下发到设备播放。
 *
 * 没用新 Activity：BLE 管理器是本 Activity 私有的实例，建新 Activity 要把
 * BLE 改成单例/前台服务才能跨页不断连接，改动大；同一 Activity 内切页面
 * （layoutMain / layoutPlayback 互斥显示）改动最小且能跑通，AndroidManifest
 * 不用新增注册。
 *
 * 流程：按原 App 策略扫描手电（名字含 SANWU_Torch / SANWU Torch / KT6368A
 *   才算手电，6 秒，按 RSSI 排序，扫到第一个自动连）
 *   → 订阅通知（等 LF 上报只做显示，不卡流程）。
 * 认证不在本 App 做：先在原 App 里过认证（设备解锁后接受命令），再用本 App
 * 下发。没设密码的手电不发 LF，本 App 不等它。
 *
 * 安全行为：发送结束自动关断；
 * 切后台（onPause）立即停止发送并关断；断开连接时先发 SIB1 再断开。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var ble: TorchBleManager
    private lateinit var sender: MorseSender
    private lateinit var settings: MorseSettings

    private val foundDevices = mutableListOf<TorchBleManager.ScannedDevice>()
    private lateinit var deviceAdapter: GlassArrayAdapter
    private var selectedDevice: BluetoothDevice? = null

    /** 已保存的莫斯码模式（SharedPreferences 持久化）。 */
    private var presets = mutableListOf<MorsePreset>()
    private lateinit var presetAdapter: GlassArrayAdapter
    /** 当前壁纸明暗（默认浅色，与天蓝默认背景一致，壁纸算好后由回调更新）。 */
    private var wallpaperDark = false
    /** 拉条节流：上次下发功率的时间与进度（拖动太快时 50ms 最多发一次，停下时补发最终值）。 */
    private var lastPowerSendMs = 0L
    private var lastPowerProgress = -1

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted ->
        if (granted.values.all { it }) {
            ble.startScan()
        } else if (granted[Manifest.permission.ACCESS_FINE_LOCATION] == false) {
            // Android 12+ 上 BLUETOOTH_SCAN 未声明 neverForLocation 时，
            // 没有定位权限扫描会静默返回空结果、不报错。
            ble.appendLog("需要定位权限才能扫描（安卓要求），请在设置里允许定位权限")
            toast("需要定位权限才能扫描，请在设置里允许定位权限")
        } else {
            toast("需要蓝牙权限才能扫描")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 沉浸式状态栏 / 导航栏：内容延伸到栏下（壁纸全屏铺底），栏本身透明；
        // ScrollView 按系统栏高度留白（下面 OnApplyWindowInsetsListener），内容不被栏盖住。
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT

        // 日志文件先初始化，壁纸加载的诊断日志才能写进去。
        LogFile.init(applicationContext)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.svContent) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val pad = (16 * resources.displayMetrics.density).toInt()
            v.setPadding(pad, pad + bars.top, pad, pad + bars.bottom)
            insets
        }

        // 毛玻璃背景：手机壁纸预模糊版，全 App 共用一份；先按浅色兜底配文字，
        // 壁纸算好（或换壁纸）后回调 applyWallpaperTheme 更新文字和遮罩。
        applyWallpaperTheme(false)
        WallpaperBackground.init(applicationContext)
        WallpaperBackground.observe(
            lifecycleScope,
            binding.ivWallpaper,
            binding.viewScrim,
        ) { isDark -> applyWallpaperTheme(isDark) }

        settings = MorseSettings.load(applicationContext)

        ble = TorchBleManager(applicationContext)
        sender = MorseSender(ble, lifecycleScope)
        sender.onProgress = { p ->
            runOnUiThread {
                binding.tvProgress.text =
                    "发送中：第 ${p.index + 1}/${p.total} 位，${if (p.bit == '1') "亮" else "灭"}"
            }
        }
        sender.onFinished = { stopped ->
            runOnUiThread {
                binding.tvProgress.text = if (stopped) "已停止，已关断" else "发送完成，已关断"
                updateSendButtons()
            }
        }
        ble.onDisconnected = {
            runOnUiThread {
                sender.stop()
                binding.tvProgress.text = "已断开，已关断"
                updateSendButtons()
            }
        }

        // 播放页返回键：先回主页，不直接退出 App。
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.layoutPlayback.visibility == View.VISIBLE) {
                    showPlayback(false)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        deviceAdapter = GlassArrayAdapter(this)
        binding.lvDevices.adapter = deviceAdapter
        binding.lvDevices.setOnItemClickListener { _, _, position, _ ->
            selectedDevice = foundDevices.getOrNull(position)?.device
            binding.tvSelected.text = selectedDevice?.let {
                "已选：${it.name ?: "(无名)"} ${it.address}"
            } ?: "未选设备"
            updateSendButtons()
        }

        binding.btnScan.setOnClickListener { requestPermissionsAndScan() }
        binding.btnExportLog.setOnClickListener {
            val intent = LogFile.shareIntent(applicationContext)
            if (intent == null) {
                toast("还没有日志文件")
            } else {
                startActivity(Intent.createChooser(intent, "导出日志"))
            }
        }
        binding.btnConnect.setOnClickListener {
            val device = selectedDevice ?: run {
                toast("先在列表里选一个设备")
                return@setOnClickListener
            }
            ble.connectWithContext(applicationContext, device)
        }
        binding.btnDisconnect.setOnClickListener { ble.disconnect() }

        // SIB 开关：激光开 SIB2、LED 开 SIB3，关都是 SIB1（全关）。
        binding.btnSibLaserOn.setOnClickListener {
            ble.write(Protocol.Channel.LASER.switchOnCommand())
        }
        binding.btnSibLaserOff.setOnClickListener { ble.write(Protocol.TURN_OFF_COMMAND) }
        binding.btnSibLedOn.setOnClickListener {
            ble.write(Protocol.Channel.LED.switchOnCommand())
        }
        binding.btnSibLedOff.setOnClickListener { ble.write(Protocol.TURN_OFF_COMMAND) }

        // 功率拉条：0–100%，步进 0.1%（max=1000）。拖动实时下发功率命令，
        // 拖太快时 50ms 最多发一次，停下时补发最终值；拉到 0% 发字面功率 0（灭）。
        binding.sbPower.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                binding.tvPowerPercent.text = "%.1f%%".format(progress / 10.0)
                val now = System.currentTimeMillis()
                if (now - lastPowerSendMs >= 50) {
                    sendPowerPercent(progress / 10.0)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {}

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                // 停下时补发最终值（拖动中被节流漏掉的部分）。
                if (seekBar.progress != lastPowerProgress) {
                    sendPowerPercent(seekBar.progress / 10.0)
                }
            }
        })

        binding.btnTurnOff.setOnClickListener { ble.write(Protocol.TURN_OFF_COMMAND) }

        // 已保存的模式列表：点一下按这条的参数直接下发；长按删除。
        presets = MorsePresetStore.load(applicationContext)
        presetAdapter = GlassArrayAdapter(this)
        binding.lvPresets.adapter = presetAdapter
        binding.lvPresets.setOnItemClickListener { _, _, position, _ ->
            presets.getOrNull(position)?.let { applyPreset(it) }
        }
        binding.lvPresets.setOnItemLongClickListener { _, _, position, _ ->
            val preset = presets.getOrNull(position) ?: return@setOnItemLongClickListener true
            val deleteDialog = AlertDialog.Builder(this)
                .setTitle("删除模式")
                .setMessage("删掉“${preset.name}”？")
                .setPositiveButton("删除") { _, _ ->
                    presets.removeAt(position)
                    MorsePresetStore.save(applicationContext, presets)
                    refreshPresetList()
                    toast("已删除")
                }
                .setNegativeButton("取消", null)
                .show()
            Glass.styleDialog(deleteDialog)
            true
        }
        binding.btnSavePreset.setOnClickListener { saveCurrentAsPreset() }
        refreshPresetList()

        // 模式编辑 → 摩斯码实时播放页。
        binding.btnOpenPlayback.setOnClickListener { showPlayback(true) }
        binding.btnBackToMain.setOnClickListener {
            if (sender.isSending) sender.stop()
            showPlayback(false)
        }
        binding.btnSettings.setOnClickListener { openSettingsDialog() }
        binding.btnDownload.setOnClickListener { startSending() }
        binding.btnStop.setOnClickListener {
            sender.stop()
            binding.tvProgress.text = "已停止，已关断"
            updateSendButtons()
        }

        lifecycleScope.launch { ble.state.collectLatest { updateSendButtons() } }
        lifecycleScope.launch { ble.log.collectLatest { binding.tvLog.text = it } }
        lifecycleScope.launch {
            ble.scanResults.collectLatest { devices ->
                foundDevices.clear()
                foundDevices.addAll(devices)
                deviceAdapter.clear()
                deviceAdapter.addAll(
                    devices.map { "${it.name ?: "(无名)"} ${it.device.address} RSSI ${it.rssi} dBm" },
                )
            }
        }
        lifecycleScope.launch {
            ble.deviceInfo.collectLatest { info ->
                binding.tvDeviceInfo.text = buildString {
                    append("LF 上报：${if (info.devicePasswordReceived) "已收到" else "未收到"}")
                    append("　弱功率：激光 ${info.weakLaser} / LED ${info.weakLed} / 多灯 ${info.weakLedMulti}")
                    append("\n最大值：激光 ${info.maxLaser ?: "-"} / LED ${info.maxLed ?: "-"} / 多灯 ${info.maxLedMulti ?: "-"}")
                }
            }
        }
        refreshSettingsSummary()
        updateSendButtons()
        ble.appendLog(
            "日志文件：${LogFile.currentFile()?.absolutePath ?: "未创建"}（点“导出日志”可分享）",
        )
    }

    /** 切后台立即停止发送并关断，不后台常驻。 */
    override fun onPause() {
        if (sender.isSending) sender.stop()
        super.onPause()
    }

    override fun onDestroy() {
        ble.disconnect()
        super.onDestroy()
    }

    /** 主页 / 播放页切换（同一 Activity 内互斥显示）。 */
    private fun showPlayback(show: Boolean) {
        binding.layoutMain.visibility = if (show) View.GONE else View.VISIBLE
        binding.layoutPlayback.visibility = if (show) View.VISIBLE else View.GONE
        if (show) refreshSettingsSummary()
        updateSendButtons()
    }

    private fun refreshSettingsSummary() {
        binding.tvSettingsSummary.text = settings.summary()
    }

    /** “设置参数”弹窗：间隔时间、开始功率、结束功率、光源；点保存持久化。 */
    private fun openSettingsDialog() {
        val dialogBinding = DialogMorseSettingsBinding.inflate(layoutInflater)
        dialogBinding.etSettingsInterval.setText(settings.intervalMs.toString())
        dialogBinding.etSettingsStartPower.setText(settings.startPercent.toString())
        dialogBinding.etSettingsEndPower.setText(settings.endPercent.toString())
        when (settings.channel) {
            Protocol.Channel.LASER -> dialogBinding.rbSettingsLaser.isChecked = true
            Protocol.Channel.LED_MULTI -> dialogBinding.rbSettingsMulti.isChecked = true
            else -> dialogBinding.rbSettingsLed.isChecked = true
        }
        when (settings.mode) {
            MorseSender.SendMode.SWITCH -> dialogBinding.rbSettingsSwitch.isChecked = true
            else -> dialogBinding.rbSettingsPower.isChecked = true
        }
        dialogBinding.cbSettingsRugby.isChecked = settings.isRugby
        dialogBinding.cbSettingsFadeInOut.isChecked = settings.fadeInOut

        AlertDialog.Builder(this)
            .setTitle("设置参数")
            .setView(dialogBinding.root)
            .setPositiveButton("保存") { _, _ ->
                val interval = dialogBinding.etSettingsInterval.text.toString().toLongOrNull()
                val start = dialogBinding.etSettingsStartPower.text.toString().toIntOrNull()
                val end = dialogBinding.etSettingsEndPower.text.toString().toIntOrNull()
                if (interval == null || start == null || end == null) {
                    toast("间隔时间和功率都请输入数字")
                    return@setPositiveButton
                }
                val channel = when (dialogBinding.rgSettingsChannel.checkedRadioButtonId) {
                    R.id.rbSettingsLaser -> Protocol.Channel.LASER
                    R.id.rbSettingsMulti -> Protocol.Channel.LED_MULTI
                    else -> Protocol.Channel.LED
                }
                val mode = if (dialogBinding.rbSettingsSwitch.isChecked) {
                    MorseSender.SendMode.SWITCH
                } else {
                    MorseSender.SendMode.POWER
                }
                val newSettings = MorseSettings(
                    intervalMs = interval,
                    startPercent = start,
                    endPercent = end,
                    channel = channel,
                    mode = mode,
                    fadeInOut = dialogBinding.cbSettingsFadeInOut.isChecked,
                    isRugby = dialogBinding.cbSettingsRugby.isChecked,
                )
                val error = newSettings.validate()
                if (error != null) {
                    toast(error)
                    return@setPositiveButton
                }
                settings = newSettings
                settings.save(applicationContext)
                refreshSettingsSummary()
                toast("参数已保存")
            }
            .setNegativeButton("取消", null)
            .show()
            .also { Glass.styleDialog(it) }
    }

    private fun requestPermissionsAndScan() {
        val permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Android 12+：BLUETOOTH_SCAN 未声明 neverForLocation，
            // 必须同时给定位权限，否则扫描静默返回空结果、不报错。
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.ACCESS_FINE_LOCATION,
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) ble.startScan() else permissionLauncher.launch(missing.toTypedArray())
    }

    /**
     * 手动功率：按拉条百分比发当前设置里选中的通道的功率命令。
     * percent=0.0 时发字面功率 0（SDB0/SCB0/SMB0），
     * 用来验证字面 0 是否合法——按公式算 0% 会得到 raw=weak（弱亮），那不是灭。
     */
    private fun manualPower(percent: Double) {
        sendPowerPercent(percent)
    }

    /** 按百分比发功率命令（拉条与手动共用）。percent 为 0.0–100.0，步进 0.1%。 */
    private fun sendPowerPercent(percent: Double) {
        val channel = settings.channel
        val raw = if (percent == 0.0) {
            0
        } else {
            val info = ble.deviceInfo.value
            val (weak, max, locked) = when (channel) {
                Protocol.Channel.LASER -> Triple(info.weakLaser, info.maxLaser, info.laserLocked)
                Protocol.Channel.LED -> Triple(info.weakLed, info.maxLed, info.ledLocked)
                Protocol.Channel.LED_MULTI ->
                    Triple(info.weakLedMulti, info.maxLedMulti, info.ledMultiLocked)
            }
            Protocol.powerRaw(percent, weak, max, locked)
        }
        lastPowerSendMs = System.currentTimeMillis()
        lastPowerProgress = (percent * 10).toInt()
        ble.write(Protocol.powerCommand(channel, raw))
    }

    /** 刷新“已保存的模式”列表。 */
    private fun refreshPresetList() {
        presetAdapter.clear()
        presetAdapter.addAll(presets.map { it.summary() })
    }

    /** “保存当前模式”：弹框让用户起模式名（预填自动名，可改），保存当前码 + 当前参数。 */
    private fun saveCurrentAsPreset() {
        val bits = binding.etBits.text.toString().trim()
        if (!Protocol.isValidBits(bits)) {
            toast("输入只允许 0/1，其他字符请删掉")
            return
        }
        val draft = MorsePreset(
            name = "",
            bits = bits,
            intervalMs = settings.intervalMs,
            startPercent = settings.startPercent,
            endPercent = settings.endPercent,
            channel = settings.channel,
            mode = settings.mode,
            fadeInOut = settings.fadeInOut,
            isRugby = settings.isRugby,
        )
        val input = EditText(this).apply {
            setText(draft.autoName())
            selectAll()
            background = ContextCompat.getDrawable(context, R.drawable.glass_textfield)
            setTextColor(Glass.INK)
            val pad = (12 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        AlertDialog.Builder(this)
            .setTitle("保存模式")
            .setMessage("模式名（可改）：")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val name = input.text.toString().trim().ifEmpty { draft.autoName() }
                presets.add(draft.copy(name = name))
                MorsePresetStore.save(applicationContext, presets)
                refreshPresetList()
                toast("已保存：$name")
            }
            .setNegativeButton("取消", null)
            .show()
            .also { Glass.styleDialog(it) }
    }

    /** 点列表条目：把这条的参数设为当前参数，码填进输入框，直接下发。 */
    private fun applyPreset(preset: MorsePreset) {
        if (sender.isSending) return toast("正在发送中")
        settings = MorseSettings(
            intervalMs = preset.intervalMs,
            startPercent = preset.startPercent,
            endPercent = preset.endPercent,
            channel = preset.channel,
            mode = preset.mode,
            fadeInOut = preset.fadeInOut,
            isRugby = preset.isRugby,
        )
        settings.save(applicationContext)
        binding.etBits.setText(preset.bits)
        refreshSettingsSummary()
        startSending()
    }

    /** “下发到设备”：按已保存的设置参数，把输入的莫斯码实时逐位下发。 */
    private fun startSending() {
        if (sender.isSending) return toast("正在发送中")
        val bits = binding.etBits.text.toString().trim()
        if (!Protocol.isValidBits(bits)) {
            toast("输入只允许 0/1，其他字符请删掉")
            return
        }
        sender.send(
            bits = bits,
            bitWidthMs = settings.intervalMs,
            startPercent = settings.startPercent,
            endPercent = settings.endPercent,
            channel = settings.channel,
            mode = settings.mode,
            isRugby = settings.isRugby,
            fadeInOut = settings.fadeInOut,
        )
        binding.tvProgress.text = "发送中：共 ${bits.length} 位"
        updateSendButtons()
    }

    private fun updateSendButtons() {
        // 认证在原 App 做，本 App 只要求“已连接”就能发。
        val connected = ble.state.value == TorchBleManager.ConnectionState.CONNECTED ||
            ble.state.value == TorchBleManager.ConnectionState.AUTHENTICATED
        val sending = sender.isSending
        binding.btnDownload.isEnabled = connected && !sending
        binding.btnSettings.isEnabled = !sending
        binding.btnStop.isEnabled = sending
        binding.sbPower.isEnabled = connected
        binding.btnTurnOff.isEnabled = connected
        binding.btnSibLaserOn.isEnabled = connected
        binding.btnSibLaserOff.isEnabled = connected
        binding.btnSibLedOn.isEnabled = connected
        binding.btnSibLedOff.isEnabled = connected
        binding.tvStatus.text = when (ble.state.value) {
            TorchBleManager.ConnectionState.AUTHENTICATED -> "状态：已认证"
            TorchBleManager.ConnectionState.CONNECTED -> "状态：已连接，未认证"
            TorchBleManager.ConnectionState.CONNECTING -> "状态：连接中…"
            TorchBleManager.ConnectionState.SCANNING -> "状态：扫描中…"
            TorchBleManager.ConnectionState.DISCONNECTED -> "状态：已断开"
            TorchBleManager.ConnectionState.IDLE -> "状态：未连接"
        }
    }

    /**
     * 按壁纸明暗调整文字颜色：深壁纸用暖白字，浅壁纸用墨字。
     * 所有按钮都是竹青底、白字（主按钮实竹青，次按钮浅一档竹青玻璃）；列表项通过适配器刷新。
     * 遮罩和壁纸位图由 WallpaperBackground.observe 直接写到 viewScrim / ivWallpaper。
     * 状态栏 / 导航栏图标颜色也跟壁纸走（浅壁纸用深色图标，深壁纸用浅色图标）。
     */
    private fun applyWallpaperTheme(isDark: Boolean) {
        wallpaperDark = isDark
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = !isDark
        controller.isAppearanceLightNavigationBars = !isDark
        val primary = Glass.textPrimary(isDark)
        val secondary = Glass.textSecondary(isDark)
        binding.tvStatus.setTextColor(primary)
        binding.tvDeviceInfo.setTextColor(secondary)
        binding.tvSelected.setTextColor(secondary)
        binding.tvPowerPercent.setTextColor(primary)
        binding.tvSettingsSummary.setTextColor(secondary)
        binding.tvProgress.setTextColor(secondary)
        binding.tvLog.setTextColor(primary)
        binding.tvTitleManual.setTextColor(primary)
        binding.tvTitleMode.setTextColor(primary)
        binding.tvTitleLog.setTextColor(primary)
        binding.tvTitlePlayback.setTextColor(primary)
        binding.tvTitlePresets.setTextColor(primary)
        binding.etBits.setTextColor(primary)
        binding.etBits.setHintTextColor(Glass.textHint(isDark))
        listOf(
            binding.btnConnect, binding.btnDisconnect, binding.btnTurnOff,
            binding.btnSibLaserOn, binding.btnSibLaserOff, binding.btnSibLedOn,
            binding.btnSibLedOff, binding.btnSettings, binding.btnStop,
            binding.btnSavePreset, binding.btnExportLog, binding.btnBackToMain,
        ).forEach { it.setTextColor(Glass.PAPER) }
        if (::deviceAdapter.isInitialized) deviceAdapter.setDarkText(isDark)
        if (::presetAdapter.isInitialized) presetAdapter.setDarkText(isDark)
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
