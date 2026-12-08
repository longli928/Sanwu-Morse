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
 *   1. 功率命令（缺省）：1 -> 在一位的时间内从开始功率渐变到结束功率，
 *      每 50ms 发一次功率命令线性插值（开始=结束（缺省）时每位只发一次）。
 *      淡入淡出勾选时，亮位在一拍内从开始/结束里较小的值线性升到较大的值，
 *      再线性回到较小的值。步数按 50ms 一步向下取整，平均不足 50ms 时减
 *      到一步（只发一次）；淡入淡出步数取奇数，中间一步正好到最大值。
 *      0 -> 同通道 + 字面 raw(0)，不走换算公式。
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
        fadeInOut: Boolean = false,
    ) = send(bits, bitWidthMs, brightnessPercent, brightnessPercent, channel, mode, isRugby, fadeInOut)

    /**
     * 新入口（“设置参数”保存的参数）：
     * - 亮位（1）：在一位的时间内从开始功率渐变到结束功率，每 50ms 发一次
     *   功率命令线性插值，最后一步正好落在结束功率；开始=结束时只发一次。
     *   淡入淡出勾选时，亮位在一拍内从开始/结束里较小的值线性升到较大的值，
     *   再线性回到较小的值（步数取奇数，中间一步正好到最大值）。
     *   步数按 50ms 一步向下取整，平均不足 50ms 时减到一步（只发一次）。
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
        fadeInOut: Boolean = false,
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
                                if (rawEnd != rawStart) {
                                    if (fadeInOut) {
                                        // 淡入淡出：一位内从较小值线性升到较大值，
                                        // 再线性回到较小的值。步数按 50ms 一步向下
                                        // 取整；偶数步减一（保证中间一步正好到最大
                                        // 值，且平均步距不低于 50ms）；不足一步时
                                        // 只发一次（停在较小值）。
                                        val minRaw = minOf(rawStart, rawEnd)
                                        val maxRaw = maxOf(rawStart, rawEnd)
                                        var steps = (bitWidthMs / 50).toInt()
                                        if (steps % 2 == 0) steps -= 1
                                        if (steps < 1) steps = 1
                                        val stepDelay = bitWidthMs / steps
                                        for (i in 0 until steps) {
                                            val tri = if (steps == 1) 0.0
                                                else 1.0 - kotlin.math.abs(2.0 * i / (steps - 1) - 1.0)
                                            val raw = minRaw + ((maxRaw - minRaw) * tri).toInt()
                                            ble.write(Protocol.powerCommand(channel, raw))
                                            if (i == 0) onProgress?.invoke(Progress(index, bits.length, bit))
                                            delay(stepDelay)
                                        }
                                    } else {
                                        // 渐变：每 50ms 发一次功率命令，从开始功率
                                        // 线性插值到结束功率，最后一步正好落在结束功率。
                                        // 步数按 50ms 一步向下取整；平均不足 50ms
                                        // 时减到一步（只发一次开始功率）。
                                        val steps = maxOf(1, (bitWidthMs / 50).toInt())
                                        val stepDelay = bitWidthMs / steps
                                        for (i in 0 until steps) {
                                            val raw = if (steps == 1) rawStart
                                                else rawStart + (rawEnd - rawStart) * i / (steps - 1)
                                            ble.write(Protocol.powerCommand(channel, raw))
                                            if (i == 0) onProgress?.invoke(Progress(index, bits.length, bit))
                                            delay(stepDelay)
                                        }
                                    }
                                } else {
                                    ble.write(Protocol.powerCommand(channel, rawStart))
                                    onProgress?.invoke(Progress(index, bits.length, bit))
                                    delay(bitWidthMs)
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
