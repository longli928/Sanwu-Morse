package com.longli.sanwumorse.morse

import com.longli.sanwumorse.ble.Protocol
import com.longli.sanwumorse.ble.TorchBleManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 方案 B：实时逐位发送。
 *
 * - 输入只含 0/1（调用方已校验），每位一步，连续相同的位不合并。
 * - 用协程 delay 定时，不忙等；停止立即取消并关断。
 * - 两种发送方式：
 *   1. 功率命令（缺省）：1 -> 位开始发开始功率的 raw，位结束时若结束功率
 *      与开始功率不同再发一次结束功率的 raw；开始=结束（缺省）时每位只发
 *      一次。0 -> 同通道 + 字面 raw(0)，不走换算公式。
 *      SDB0 / SCB0 / SMB0 是否合法未验证；若实测 0 位不灭，改用方式 2。
 *   2. SIB 开关命令：1 -> SIB2（激光）/ SIB3（LED 普通）/ SIB6（LED rugby），
 *      0 -> SIB1 全关。开始/结束功率对开关方式不适用。
 * - 发送结束自动关断（功率 0 或 SIB1，与所选方式一致）并恢复之前状态。
 *   “恢复之前状态”在本工具里定义为：关断（发送前灯是灭的，测试工具不保存原亮度）。
 *   若后续要接原 App 的控制页，恢复逻辑应改为发回发送前的功率值。
 *
 * 回调去重：用 generation 计数，旧任务被新发送顶掉或被取消时，它的 finally
 * 只关断，不再调 onFinished，避免一次发送回调两次。
 */
class MorseSender(
    private val ble: TorchBleManager,
    private val scope: CoroutineScope,
) {
    enum class SendMode { POWER, SWITCH }

    data class Progress(val index: Int, val total: Int, val bit: Char)

    var onProgress: ((Progress) -> Unit)? = null
    var onFinished: ((stopped: Boolean) -> Unit)? = null

    private var job: Job? = null
    private var generation = 0
    private var stoppedByUser = false

    val isSending: Boolean
        get() = job?.isActive == true

    /**
     * 旧入口（开始功率 = 结束功率 = brightnessPercent），供手动验证等调用方使用。
     */
    fun send(
        bits: String,
        bitWidthMs: Long,
        brightnessPercent: Int,
        channel: Protocol.Channel,
        mode: SendMode,
        isRugby: Boolean = false,
    ) = send(bits, bitWidthMs, brightnessPercent, brightnessPercent, channel, mode, isRugby)

    /**
     * 新入口（“设置参数”保存的参数）：
     * - 亮位（1）：位开始发开始功率的 raw；delay(bitWidthMs) 后，若结束功率与
     *   开始功率不同，再发一次结束功率的 raw（该值只在下一位开始前短暂存在，
     *   随后即被下一位的开始功率命令或结束关断覆盖；开始=结束时不重发）。
     * - 暗位（0）：发字面功率 0（SDB0 / SCB0 / SMB0），不走换算公式——按公式
     *   算 0% 会得到 raw=weak（弱亮），那不是灭。字面 0 是否合法未验证，见 README。
     * - SIB 开关方式：开始/结束功率不适用，沿用 1->开命令、0->SIB1。
     */
    fun send(
        bits: String,
        bitWidthMs: Long,
        startPercent: Int,
        endPercent: Int,
        channel: Protocol.Channel,
        mode: SendMode,
        isRugby: Boolean = false,
    ) {
        require(Protocol.isValidBits(bits)) { "输入只允许 0/1" }
        job?.cancel()
        stoppedByUser = false
        generation += 1
        val myGeneration = generation
        val info = ble.deviceInfo.value
        val (weak, max, locked) = when (channel) {
            Protocol.Channel.LASER -> Triple(info.weakLaser, info.maxLaser, info.laserLocked)
            Protocol.Channel.LED -> Triple(info.weakLed, info.maxLed, info.ledLocked)
            Protocol.Channel.LED_MULTI ->
                Triple(info.weakLedMulti, info.maxLedMulti, info.ledMultiLocked)
        }
        val rawStart = Protocol.powerRaw(startPercent, weak, max, locked)
        val rawEnd = Protocol.powerRaw(endPercent, weak, max, locked)
        job = scope.launch(Dispatchers.IO) {
            try {
                for ((index, bit) in bits.withIndex()) {
                    when (mode) {
                        SendMode.POWER -> {
                            if (bit == '1') {
                                ble.write(Protocol.powerCommand(channel, rawStart))
                                onProgress?.invoke(Progress(index, bits.length, bit))
                                delay(bitWidthMs)
                                // 位结束：结束功率不同时再发一次结束功率的 raw。
                                if (rawEnd != rawStart) {
                                    ble.write(Protocol.powerCommand(channel, rawEnd))
                                }
                            } else {
                                // 0 位发字面 0，不走公式。
                                ble.write(Protocol.powerCommand(channel, 0))
                                onProgress?.invoke(Progress(index, bits.length, bit))
                                delay(bitWidthMs)
                            }
                        }
                        SendMode.SWITCH -> {
                            ble.write(Protocol.switchCommand(channel, bit, isRugby))
                            onProgress?.invoke(Progress(index, bits.length, bit))
                            delay(bitWidthMs)
                        }
                    }
                }
            } finally {
                // 发送结束（正常结束或被取消）都关断，不把灯留在亮的状态。
                turnOff(channel, mode)
                if (myGeneration == generation) onFinished?.invoke(stoppedByUser)
            }
        }
    }

    /** 停止按钮 / 切后台：立即取消，finally 里关断并回调一次。 */
    fun stop() {
        stoppedByUser = true
        job?.cancel()
        job = null
    }

    private fun turnOff(channel: Protocol.Channel, mode: SendMode) {
        when (mode) {
            SendMode.POWER -> {
                // 发字面功率 0，不走换算公式（公式算 0% 会得到 raw=weak，不是灭）。
                // 字面 0 是否合法未验证；若实测不灭，UI 切到 SIB 开关方式。
                ble.write(Protocol.powerCommand(channel, 0))
            }
            SendMode.SWITCH -> ble.write(Protocol.TURN_OFF_COMMAND)
        }
    }
}
