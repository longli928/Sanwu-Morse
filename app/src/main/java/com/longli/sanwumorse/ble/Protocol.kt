package com.longli.sanwumorse.ble

import java.util.UUID
import kotlin.math.roundToInt

/**
 * SANWUTorch 1.4.1 BLE 协议（方案 B：实时逐位发送）。
 *
 * 依据：~/workspace/sanwu-torch/REVERSE_REPORT.md
 * “Blutter 反汇编补充（2026-12-08）”一节（Blutter 反汇编 + 对象池）。
 * 已作废的 BLUTTER_FINDINGS.md 的通道映射不要用。
 *
 * 已验证：
 * - 服务 FFF0（代码取服务 UUID 的第 4–16 位与 "FFF0" 比较）；全称未确认，
 *   这里按蓝牙 16-bit 扩展推断为 0000fff0-0000-1000-8000-00805f9b34fb。
 * - 写特征 0000fff1-0000-1000-8000-00805f9b34fb（确认，全称 == 比较）。
 * - 命令 ASCII 文本 + "\r\n"，UTF-8，无响应写，发送队列 30ms 逐条。
 * - 实时功率：激光 "SDB"+raw，普通 LED "SCB"+raw，多灯 LED "SMB"+raw。
 *   raw = weak + percent*(1000-weak)/100，weak 为设备上报的弱功率值。
 * - 开关：SIB1=全关，SIB2=激光开，SIB3=LED 开（普通），SIB6=LED 开（rugby）。
 *   SIB→等回包→CIB 的 select 流程只用于 rugby 界面，普通界面直接发 SIB，不要走 select。
 * - 认证：设备上报 LF<6位密码>，App 本地比对，相等发字面命令 "SLE)" 解锁。
 *
 * 未验证（不要当定论用，见 README 的联调清单）：
 * - SDB0 / SCB0 / SMB0（功率 0）是否合法。
 * - weak 值（DH / CH / MH）的实测取值；DI / CI / MI 最大值与 DL / CL / ML 锁定语义。
 * - C / M 通道各指哪个物理通道；FFF1 的 properties；服务 UUID 全称。
 */
object Protocol {

    /** 服务 UUID：16-bit 短形式 FFF0，全称是推断，未确认。 */
    const val SERVICE_UUID_16 = "FFF0"
    val SERVICE_UUID: UUID = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb")

    /** 写特征 UUID：确认。 */
    val CHARACTERISTIC_UUID: UUID =
        UUID.fromString("0000fff1-0000-1000-8000-00805f9b34fb")

    /** CCCD：用于打开通知。 */
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val UNLOCK_COMMAND = "SLE)" // 含右括号，原样如此
    const val TURN_OFF_COMMAND = "SIB1" // 全关

    /** 原 App 发送队列的节拍：30ms 逐条。 */
    const val SEND_QUEUE_INTERVAL_MS = 30L

    enum class Channel(val powerPrefix: String) {
        LASER("SDB"),      // 激光
        LED("SCB"),        // 普通 LED（isMultiLed 为假时）
        LED_MULTI("SMB");  // 多灯 LED（isMultiLed 为真时）。SMB 只是多灯通道，不是主通道。

        /** 开关命令版的“开”命令。rugby 机型 LED 开用 SIB6，见 [switchOnCommand]。 */
        fun switchOnCommand(isRugby: Boolean = false): String = when (this) {
            LASER -> "SIB2"
            LED -> if (isRugby) "SIB6" else "SIB3"
            LED_MULTI -> if (isRugby) "SIB6" else "SIB3"
        }
    }

    /**
     * 功率换算：raw = weak + percent*(1000-weak)/100。
     * weak 未知时按 0 算（即 100% -> 1000）；实测以设备上报的 DH / CH / MH 为准。
     * maxLocked 为真且有 max 值时钳制到最大值（原 App 的限幅行为）。
     */
    fun powerRaw(percent: Int, weak: Int, max: Int? = null, maxLocked: Boolean = false): Int {
        val p = percent.coerceIn(0, 100)
        val w = weak.coerceIn(0, 1000)
        var raw = w + p * (1000 - w) / 100
        if (maxLocked && max != null) raw = minOf(raw, max)
        return raw.coerceIn(0, 1000)
    }

    /**
     * 功率换算（Double 版，供 0.1% 步进的拉条用）：raw = weak + percent*(1000-weak)/100。
     * percent 是 0.0–100.0 的小数；结果四舍五入到整数 raw。
     */
    fun powerRaw(percent: Double, weak: Int, max: Int? = null, maxLocked: Boolean = false): Int {
        val p = percent.coerceIn(0.0, 100.0)
        val w = weak.coerceIn(0, 1000)
        var raw = (w + p * (1000 - w) / 100).roundToInt()
        if (maxLocked && max != null) raw = minOf(raw, max)
        return raw.coerceIn(0, 1000)
    }

    /** 功率命令，如 "SDB750"、"SCB1000"。不含 "\r\n"，发送层统一补。 */
    fun powerCommand(channel: Channel, raw: Int): String = channel.powerPrefix + raw

    /** 开关命令版：1 -> 开命令，0 -> SIB1 全关。 */
    fun switchCommand(channel: Channel, bit: Char, isRugby: Boolean = false): String =
        if (bit == '1') channel.switchOnCommand(isRugby) else TURN_OFF_COMMAND

    /** 校验 0/1 输入：只含 0/1 且非空。含其他字符时拒绝，不静默过滤。 */
    fun isValidBits(input: String): Boolean =
        input.isNotEmpty() && input.all { it == '0' || it == '1' }

    /** 6 位纯数字密码。 */
    fun isValidPassword(input: String): Boolean = input.matches(Regex("^\\d{6}$"))
}
