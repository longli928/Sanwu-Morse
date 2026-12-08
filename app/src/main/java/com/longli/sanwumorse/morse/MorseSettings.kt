package com.longli.sanwumorse.morse

import android.content.Context
import com.longli.sanwumorse.ble.Protocol

/**
 * 摩斯码实时播放的设置参数（“设置参数”页保存的内容）。
 *
 * 持久化：SharedPreferences（"morse_playback"），保存后下次打开沿用。
 * 缺省值：间隔 800ms，开始功率 100%，结束功率 100%，光源 LED 普通 SCB，
 * 发送方式功率命令，淡入淡出关，非 rugby 机型。
 *
 * 开始/结束功率在实时播放里的含义（与模式段的 S/E 同款，但这里是实时逐位）：
 * - 亮位（1）：在一位的时间内从开始功率渐变到结束功率，每 50ms 发一次
 *   功率命令线性插值；开始 = 结束（缺省）时，每位只发一次。
 * - 淡入淡出勾选时，亮位在一拍内从开始/结束里较小的值线性升到较大的值，
 *   再线性回到较小的值（步数取奇数，中间一步正好到最大值）。
 * - 暗位（0）：发字面功率 0，不用开始/结束功率；按换算公式算 0% 会得到
 *   raw=weak（弱亮）不是灭，所以 0 位特意绕开公式（见 MorseSender）。
 */
data class MorseSettings(
    val intervalMs: Long = 800L,
    val startPercent: Int = 100,
    val endPercent: Int = 100,
    val channel: Protocol.Channel = Protocol.Channel.LED,
    val mode: MorseSender.SendMode = MorseSender.SendMode.POWER,
    val fadeInOut: Boolean = false,
    val isRugby: Boolean = false,
) {
    companion object {
        private const val PREFS_NAME = "morse_playback"
        private const val KEY_INTERVAL = "interval_ms"
        private const val KEY_START = "start_percent"
        private const val KEY_END = "end_percent"
        private const val KEY_CHANNEL = "channel"
        private const val KEY_MODE = "mode"
        private const val KEY_FADE = "fade_in_out"
        private const val KEY_RUGBY = "is_rugby"

        fun load(context: Context): MorseSettings {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return MorseSettings(
                intervalMs = prefs.getLong(KEY_INTERVAL, 800L).coerceIn(50L, 5000L),
                startPercent = prefs.getInt(KEY_START, 100).coerceIn(0, 100),
                endPercent = prefs.getInt(KEY_END, 100).coerceIn(0, 100),
                channel = runCatching {
                    Protocol.Channel.valueOf(prefs.getString(KEY_CHANNEL, "LED") ?: "LED")
                }.getOrDefault(Protocol.Channel.LED),
                mode = runCatching {
                    MorseSender.SendMode.valueOf(prefs.getString(KEY_MODE, "POWER") ?: "POWER")
                }.getOrDefault(MorseSender.SendMode.POWER),
                fadeInOut = prefs.getBoolean(KEY_FADE, false),
                isRugby = prefs.getBoolean(KEY_RUGBY, false),
            )
        }
    }

    /** 校验失败时返回错误原因，否则返回 null。 */
    fun validate(): String? = when {
        intervalMs !in 50L..5000L -> "间隔时间请输入 50–5000ms"
        startPercent !in 0..100 -> "开始功率请输入 0–100%"
        endPercent !in 0..100 -> "结束功率请输入 0–100%"
        else -> null
    }

    fun save(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putLong(KEY_INTERVAL, intervalMs)
            .putInt(KEY_START, startPercent)
            .putInt(KEY_END, endPercent)
            .putString(KEY_CHANNEL, channel.name)
            .putString(KEY_MODE, mode.name)
            .putBoolean(KEY_FADE, fadeInOut)
            .putBoolean(KEY_RUGBY, isRugby)
            .apply()
    }

    /** 播放页上显示的参数摘要。 */
    fun summary(): String {
        val channelText = when (channel) {
            Protocol.Channel.LASER -> "激光 SDB"
            Protocol.Channel.LED -> "LED 普通 SCB"
            Protocol.Channel.LED_MULTI -> "多灯 SMB"
        }
        val modeText = when (mode) {
            MorseSender.SendMode.POWER -> "功率命令"
            MorseSender.SendMode.SWITCH -> "开关命令"
        }
        return "间隔 ${intervalMs}ms　开始 $startPercent%　结束 $endPercent%" +
            "\n光源 $channelText　方式 $modeText" +
            if (fadeInOut) "　淡入淡出" else "" +
            if (isRugby) "　rugby 机型" else ""
    }
}
