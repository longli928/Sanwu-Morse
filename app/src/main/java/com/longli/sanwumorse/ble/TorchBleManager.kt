package com.longli.sanwumorse.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.location.LocationManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.nio.charset.Charset
import java.util.ArrayDeque

/**
 * BLE 连接 / 认证 / 发送管理。
 *
 * 发现服务时沿用原 App 的做法：服务 UUID 取 str128 的第 4–16 位与 "FFF0" 比较，
 * 特征 UUID 全称 == 比较。写用 WRITE_TYPE_NO_RESPONSE，不等回包。
 * 发送走一条 30ms 逐条的队列（原 App SendData 的节拍）。
 *
 * 通知解析：按 "\r\n" 切行，只处理已知的行前缀。
 *  - LF<6位密码>：设备上报的密码，本地保存用于比对，UI 只显示“已收到”，不回显明文。
 *  - DH / CH / MH：弱功率值（激光 / LED / 多灯）。
 *  - DI / CI / MI：最大值；DL / CL / ML：锁定标志（0/1 语义未验证，只原样记录）。
 *  - LD<0/1>：保护开关上报。
 */
@SuppressLint("MissingPermission")
class TorchBleManager(context: Context) {

    enum class ConnectionState { IDLE, SCANNING, CONNECTING, CONNECTED, AUTHENTICATED, DISCONNECTED }

    data class DeviceInfo(
        val weakLaser: Int = 0,
        val weakLed: Int = 0,
        val weakLedMulti: Int = 0,
        val maxLaser: Int? = null,
        val maxLed: Int? = null,
        val maxLedMulti: Int? = null,
        val laserLocked: Boolean = false,
        val ledLocked: Boolean = false,
        val ledMultiLocked: Boolean = false,
        val devicePasswordReceived: Boolean = false,
        val protectionEnabled: Boolean? = null,
    )

    private val appContext = context.applicationContext
    private val bluetoothManager =
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? = bluetoothManager.adapter
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val _state = MutableStateFlow(ConnectionState.IDLE)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private val _log = MutableStateFlow("")
    val log: StateFlow<String> = _log.asStateFlow()

    private val _deviceInfo = MutableStateFlow(DeviceInfo())
    val deviceInfo: StateFlow<DeviceInfo> = _deviceInfo.asStateFlow()

    /** 一条扫描结果：设备 + 名称 + 信号强度。列表按这个显示，用户自己认手电。 */
    data class ScannedDevice(
        val device: BluetoothDevice,
        val name: String?,
        val rssi: Int,
    )

    private val _scanResults = MutableStateFlow<List<ScannedDevice>>(emptyList())
    val scanResults: StateFlow<List<ScannedDevice>> = _scanResults.asStateFlow()

    /** 设备上报的密码（LF 行）。只用于本地比对，绝不写入日志、绝不明文显示。 */
    private var devicePassword: String? = null

    private var gatt: BluetoothGatt? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var sendJob: Job? = null
    private val sendQueue: ArrayDeque<String> = ArrayDeque()
    private val rxBuffer = StringBuilder()
    /** 连上后等 LF 的超时提示任务；收到 LF / 跳过认证 / 断开时取消。 */
    private var lfWaitJob: Job? = null

    var onDisconnected: (() -> Unit)? = null

    init {
        LogFile.init(appContext)
    }

    fun appendLog(line: String) {
        _log.value = (_log.value + line + "\n").takeLast(8000)
        LogFile.append(line)
    }

    // ---- 扫描（原 App 策略：按广播名字关键词过滤 + 扫到自动连） ----
    //
    // 原 App 用 FlutterBluePlus.startScan(withKeywords =
    // ["SANWU_Torch", "SANWU Torch", "KT6368A"])，按广播名字关键词过滤，
    // 约 6 秒后停扫，按 RSSI 排序弹表。本工具照搬这个策略，但更进一步：
    // 扫到第一个名字匹配的手电就自动连，不用手动挑。
    // 原生扫描本身不过滤（过滤在回调里按名字做，和 withKeywords 同款语义），
    // 连接后发现服务时仍按 FFF0 比较，逻辑不变。
    // 6 秒超时自动停扫；扫描前先检查蓝牙与定位开关。

    /** 原 App 的 withKeywords：名字包含其中任一关键词即算手电（大小写敏感 contains）。 */
    private val scanKeywords = listOf("SANWU_Torch", "SANWU Torch", "KT6368A")

    private var scanTimeoutJob: Job? = null
    /** 本次扫描是否已自动连过（只自动连一次；手动点列表连接不受影响）。 */
    private var autoConnectedThisScan = false
    /** 本次扫描见到的不匹配设备的 MAC 集合（只计数，不进列表）。 */
    private val nonMatchingAddresses = mutableSetOf<String>()

    private fun isTorchName(name: String?): Boolean =
        name != null && scanKeywords.any { name.contains(it) }

    fun startScan() {
        // 先停掉上一次扫描再注册新的，避免每次点扫描都多注册一个
        // scanner client、点多了触到系统上限报 SCAN_FAILED_APPLICATION_REGISTRATION_FAILED。
        stopScan()
        if (adapter == null) {
            appendLog("蓝牙不可用")
            return
        }
        if (adapter.isEnabled == false) {
            appendLog("请先打开蓝牙")
            return
        }
        val locationManager =
            appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val locationOn = locationManager?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true ||
            locationManager?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) == true
        if (!locationOn) {
            appendLog("请先打开定位服务（安卓 BLE 扫描需要）")
            return
        }
        appendLog("蓝牙：开，定位服务：开")
        val scanner = adapter.bluetoothLeScanner ?: run {
            appendLog("蓝牙不可用")
            return
        }
        _scanResults.value = emptyList()
        autoConnectedThisScan = false
        nonMatchingAddresses.clear()
        _state.value = ConnectionState.SCANNING
        scanner.startScan(
            null,
            ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                // 关键：和原 App（flutter_blue_plus）对齐。只调 setScanMode 时
                // setLegacy 默认 true，只收蓝牙 4.2 及以下的 legacy 广播、
                // 只用 1M PHY；原 App 用 setLegacy(false) +
                // setPhy(PHY_LE_ALL_SUPPORTED)，扩展广播/2M PHY 也收。
                // 手电的 KT6368A 模组若用扩展广播发，我们旧设置会一个都收不到。
                .setLegacy(false)
                .setPhy(ScanSettings.PHY_LE_ALL_SUPPORTED)
                .build(),
            scanCallback,
        )
        appendLog("开始扫描手电（名字含 SANWU_Torch / KT6368A）…")
        scanTimeoutJob?.cancel()
        scanTimeoutJob = scope.launch {
            delay(6_000)
            if (_state.value == ConnectionState.SCANNING) {
                val found = _scanResults.value.size
                stopScan()
                if (found == 0) {
                    appendLog("6 秒内未发现手电")
                    if (nonMatchingAddresses.isNotEmpty()) {
                        appendLog(
                            "附近有 ${nonMatchingAddresses.size} 个其他蓝牙设备，" +
                                "但没有名字带 SANWU_Torch / KT6368A 的手电",
                        )
                    }
                } else {
                    appendLog("扫描超时，已停止，共发现 $found 个手电")
                }
            }
        }
    }

    fun stopScan() {
        scanTimeoutJob?.cancel()
        scanTimeoutJob = null
        adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        if (_state.value == ConnectionState.SCANNING) _state.value = ConnectionState.IDLE
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            val name = device.name
            // 名字不含关键词的设备只计数，不进列表、不记逐条日志。
            if (!isTorchName(name)) {
                nonMatchingAddresses.add(device.address)
                return
            }
            val entry = ScannedDevice(device, name, result.rssi)
            val current = _scanResults.value
            val index = current.indexOfFirst { it.device.address == device.address }
            // 匹配设备按 RSSI 从强到弱排序（原 App 也是按 RSSI 排序）。
            val updated = if (index >= 0) {
                current.toMutableList().also { it[index] = entry }
            } else {
                current + entry
            }.sortedByDescending { it.rssi }
            _scanResults.value = updated
            if (index < 0) {
                appendLog(
                    "发现手电：$name ${device.address} RSSI ${result.rssi} dBm",
                )
            }
            // 扫到第一个匹配的手电就自动连，本次扫描只自动连一次。
            if (!autoConnectedThisScan) {
                autoConnectedThisScan = true
                appendLog("发现手电：$name ${device.address}，自动连接…")
                connectWithContext(appContext, device)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            scanTimeoutJob?.cancel()
            scanTimeoutJob = null
            appendLog("扫描失败：$errorCode（${scanErrorText(errorCode)}）")
            _state.value = ConnectionState.IDLE
        }
    }

    /** ScanCallback 错误码翻译（ScanCallback.SCAN_FAILED_*）。 */
    private fun scanErrorText(errorCode: Int): String = when (errorCode) {
        1 -> "扫描已在进行中"
        2 -> "应用注册失败（重启 App/手机再试）"
        3 -> "内部错误"
        4 -> "功能不支持"
        5 -> "已达扫描上限"
        else -> "未知错误"
    }

    // ---- 连接 ----

    /** 连接入口。原 App 的连接超时为 5 秒，由系统层处理。 */
    fun connectWithContext(context: Context, device: BluetoothDevice) {
        stopScan()
        _state.value = ConnectionState.CONNECTING
        appendLog("连接 ${device.address} …")
        gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                appendLog("已连接，开始发现服务…")
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                appendLog("已断开（status=$status）")
                onDisconnected?.invoke()
                cleanupAfterDisconnect()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                appendLog("发现服务失败：$status")
                disconnect()
                return
            }
            // 原 App 做法：服务 UUID str128 的第 4–16 位与 "FFF0" 比较。
            val service = g.services.firstOrNull { svc ->
                val s128 = svc.uuid.toString()
                s128.length >= 16 && s128.substring(4, 8).equals(
                    Protocol.SERVICE_UUID_16,
                    ignoreCase = true,
                )
            }
            if (service == null) {
                appendLog("未找到服务 FFF0，断开")
                disconnect()
                return
            }
            // 特征 UUID 全称 == 比较。
            val characteristic = service.characteristics.firstOrNull {
                it.uuid == Protocol.CHARACTERISTIC_UUID
            }
            if (characteristic == null) {
                appendLog("未找到特征 0000fff1-…，断开")
                disconnect()
                return
            }
            writeCharacteristic = characteristic
            // 先订阅通知，再打开 CCCD（原 App 的顺序）。
            g.setCharacteristicNotification(characteristic, true)
            val cccd = characteristic.getDescriptor(Protocol.CCCD_UUID)
            if (cccd != null) {
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                val requested = g.writeDescriptor(cccd)
                appendLog("CCCD 00002902 写入请求：$requested（false 表示请求没发出去）")
            } else {
                appendLog("警告：未找到 CCCD 00002902，通知可能收不到 LF 上报")
            }
            devicePassword = null
            _deviceInfo.value = DeviceInfo()
            _state.value = ConnectionState.CONNECTED
            appendLog("已连接并订阅通知，等待设备上报 LF<密码>…")
            startSendLoop()
            // 用户可能根本没设密码：手电不发 LF，一直干等就卡死。
            // 10 秒没收到 LF 就提示一次，让用户点“没有密码，直接使用”跳过。
            lfWaitJob?.cancel()
            lfWaitJob = scope.launch {
                delay(10_000)
                if (_state.value == ConnectionState.CONNECTED &&
                    !_deviceInfo.value.devicePasswordReceived
                ) {
                    appendLog("10 秒仍未收到 LF 上报：可能未设密码，点“没有密码，直接使用”继续")
                }
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            onNotification(characteristic.value)
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            onNotification(value)
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            // status=0（GATT_SUCCESS）才算订阅真正打开；非 0 则通知收不到，
            // LF、功率上报都不会来。诊断 LF 收不到时先看这一行。
            appendLog("CCCD 写入完成：status=$status（0=成功，非 0=订阅没打开）")
        }
    }

    private fun onNotification(bytes: ByteArray) {
        val text = bytes.toString(Charset.forName("UTF-8"))
        rxBuffer.append(text)
        var idx = rxBuffer.indexOf("\r\n")
        while (idx >= 0) {
            val line = rxBuffer.substring(0, idx).trim()
            rxBuffer.delete(0, idx + 2)
            if (line.isNotEmpty()) handleLine(line)
            idx = rxBuffer.indexOf("\r\n")
        }
        // 没有换行符的残行留在 buffer 里等下一包；原 App 也是按行分发的。
    }

    private fun handleLine(line: String) {
        when {
            line.startsWith("LF") && line.length == 8 -> {
                devicePassword = line.substring(2)
                _deviceInfo.value = _deviceInfo.value.copy(devicePasswordReceived = true)
                appendLog("收到 LF 上报（密码已保存用于本地比对，不显示明文）")
            }
            line.startsWith("DH") -> parseIntAfter(line, 2)?.let {
                _deviceInfo.value = _deviceInfo.value.copy(weakLaser = it)
                appendLog("弱功率上报：激光 weak=$it")
            }
            line.startsWith("CH") -> parseIntAfter(line, 2)?.let {
                _deviceInfo.value = _deviceInfo.value.copy(weakLed = it)
                appendLog("弱功率上报：LED weak=$it")
            }
            line.startsWith("MH") -> parseIntAfter(line, 2)?.let {
                _deviceInfo.value = _deviceInfo.value.copy(weakLedMulti = it)
                appendLog("弱功率上报：多灯 weak=$it")
            }
            line.startsWith("DI") -> parseIntAfter(line, 2)?.let {
                _deviceInfo.value = _deviceInfo.value.copy(maxLaser = it)
                appendLog("最大值上报：激光 max=$it")
            }
            line.startsWith("CI") -> parseIntAfter(line, 2)?.let {
                _deviceInfo.value = _deviceInfo.value.copy(maxLed = it)
                appendLog("最大值上报：LED max=$it")
            }
            line.startsWith("MI") -> parseIntAfter(line, 2)?.let {
                _deviceInfo.value = _deviceInfo.value.copy(maxLedMulti = it)
                appendLog("最大值上报：多灯 max=$it")
            }
            line.startsWith("DL") -> _deviceInfo.value =
                _deviceInfo.value.copy(laserLocked = line == "DL0")
            line.startsWith("CL") -> _deviceInfo.value =
                _deviceInfo.value.copy(ledLocked = line == "CL0")
            line.startsWith("ML") -> _deviceInfo.value =
                _deviceInfo.value.copy(ledMultiLocked = line == "ML0")
            line.startsWith("LD") -> {
                _deviceInfo.value =
                    _deviceInfo.value.copy(protectionEnabled = line == "LD0")
                // LD 上报保护开关状态（0/1 语义未验证，只原样记录并显示）。
                // 若手电保护是关的，设备可能根本不发 LF，认证也就不需要等 LF。
                appendLog("保护开关上报：$line")
            }
            else -> appendLog("通知：$line")
        }
    }

    private fun parseIntAfter(line: String, start: Int): Int? =
        line.substring(start).toIntOrNull()

    // ---- 认证（本地比对，密码不发给设备） ----

    /**
     * 返回 null 表示认证通过（已发 "SLE)"），否则返回错误原因。
     * 密码绝不发往设备；只与设备上报的 LF 密码做本地 == 比较。
     */
    fun authenticate(input: String): String? {
        if (!Protocol.isValidPassword(input)) return "密码必须是 6 位纯数字"
        val expected = devicePassword ?: return "尚未收到设备上报的 LF<密码>，请稍等再试"
        if (input != expected) return "密码错误"
        lfWaitJob?.cancel()
        write(Protocol.UNLOCK_COMMAND)
        _state.value = ConnectionState.AUTHENTICATED
        appendLog("密码比对通过，已发 SLE) 解锁")
        return null
    }

    val isAuthenticated: Boolean
        get() = _state.value == ConnectionState.AUTHENTICATED

    /**
     * 未设密码时跳过认证：手电不发 LF，等多久都没用。
     * 仅在“已连接、未认证”时有效；成功后状态置已认证，下发按钮可用。
     * 这不绕开设备的锁：若手电实际开了密码保护，没发 SLE) 解锁的话
     * 设备会忽略命令，那时再回头输密码认证。
     */
    fun skipAuthNoPassword(): Boolean {
        if (_state.value != ConnectionState.CONNECTED) return false
        lfWaitJob?.cancel()
        _state.value = ConnectionState.AUTHENTICATED
        appendLog("未收到 LF，按未设密码处理：已跳过认证，可直接发送")
        return true
    }

    // ---- 发送（30ms 逐条队列，无响应写） ----

    /** 入队；发送层统一补 "\r\n"，UTF-8 编码。 */
    fun write(command: String) {
        synchronized(sendQueue) { sendQueue.addLast(command) }
    }

    private fun startSendLoop() {
        sendJob?.cancel()
        sendJob = scope.launch {
            while (true) {
                val cmd: String? = synchronized(sendQueue) {
                    if (sendQueue.isEmpty()) null else sendQueue.removeFirst()
                }
                if (cmd != null) {
                    writeNow(cmd)
                    delay(Protocol.SEND_QUEUE_INTERVAL_MS)
                } else {
                    delay(10)
                }
            }
        }
    }

    private fun writeNow(command: String) {
        val characteristic = writeCharacteristic ?: return
        val g = gatt ?: return
        characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        characteristic.value = (command + "\r\n").toByteArray(Charset.forName("UTF-8"))
        g.writeCharacteristic(characteristic)
    }

    // ---- 断开（先关断再断开） ----

    /**
     * 断开连接：先尽力发 SIB1 全关，再关闭 GATT。
     * 写是无响应写，关断命令只保证已入队发出，不等回包。
     */
    fun disconnect() {
        val g = gatt ?: run {
            cleanupAfterDisconnect()
            return
        }
        scope.launch {
            writeNow(Protocol.TURN_OFF_COMMAND)
            delay(120)
            try {
                g.disconnect()
            } catch (_: Exception) {
            }
            try {
                g.close()
            } catch (_: Exception) {
            }
            cleanupAfterDisconnect()
        }
    }

    private fun cleanupAfterDisconnect() {
        sendJob?.cancel()
        sendJob = null
        lfWaitJob?.cancel()
        lfWaitJob = null
        synchronized(sendQueue) { sendQueue.clear() }
        writeCharacteristic = null
        gatt = null
        devicePassword = null
        _state.value = ConnectionState.DISCONNECTED
    }
}
