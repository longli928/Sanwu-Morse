package com.longli.sanwumorse.morse

import android.content.Context
import com.longli.sanwumorse.ble.Protocol
import org.json.JSONArray
import org.json.JSONObject

/**
 * 已保存的莫斯码模式：一条莫斯码 + 下发时用的全部参数（间隔、开始/结束功率、
 * 淡入淡出、光源、发送方式、rugby），加一个用户自定义的模式名。
 *
 * 存 SharedPreferences（"morse_presets"）里一个 JSON 数组字符串，
 * 不用额外依赖（org.json 是 Android 自带的）。
 */
data class MorsePreset(
    val name: String,
    val bits: String,
    val intervalMs: Long,
    val startPercent: Int,
    val endPercent: Int,
    val channel: Protocol.Channel,
    val mode: MorseSender.SendMode,
    val fadeInOut: Boolean = false,
    val isRugby: Boolean,
) {
    fun channelLabel(): String = when (channel) {
        Protocol.Channel.LASER -> "激光"
        Protocol.Channel.LED -> "LED"
        Protocol.Channel.LED_MULTI -> "多灯"
    }

    /** 自动建议的模式名（保存时预填，用户可改）。 */
    fun autoName(): String = "$bits · ${channelLabel()} · ${intervalMs}ms"

    /** 列表里一行显示两行：名 + 参数摘要。 */
    fun summary(): String =
        "$name\n$bits · ${channelLabel()} · ${intervalMs}ms · ${startPercent}%→${endPercent}% · " +
            "${if (mode == MorseSender.SendMode.SWITCH) "开关命令" else "功率命令"}" +
            if (fadeInOut) " · 淡入淡出" else "" +
            if (isRugby) " · rugby" else ""

    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("bits", bits)
        put("intervalMs", intervalMs)
        put("startPercent", startPercent)
        put("endPercent", endPercent)
        put("channel", channel.name)
        put("mode", mode.name)
        put("fadeInOut", fadeInOut)
        put("isRugby", isRugby)
    }

    companion object {
        fun fromJson(o: JSONObject): MorsePreset = MorsePreset(
            name = o.optString("name"),
            bits = o.optString("bits"),
            intervalMs = o.optLong("intervalMs", 200),
            startPercent = o.optInt("startPercent", 100),
            endPercent = o.optInt("endPercent", 100),
            channel = runCatching {
                Protocol.Channel.valueOf(o.optString("channel", "LED"))
            }.getOrDefault(Protocol.Channel.LED),
            mode = runCatching {
                MorseSender.SendMode.valueOf(o.optString("mode", "POWER"))
            }.getOrDefault(MorseSender.SendMode.POWER),
            fadeInOut = o.optBoolean("fadeInOut", false),
            isRugby = o.optBoolean("isRugby", false),
        )
    }
}

object MorsePresetStore {
    private const val PREFS = "morse_presets"
    private const val KEY = "presets"

    fun load(context: Context): MutableList<MorsePreset> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null) ?: return mutableListOf()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length())
                .map { MorsePreset.fromJson(arr.getJSONObject(it)) }
                .toMutableList()
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    fun save(context: Context, presets: List<MorsePreset>) {
        val arr = JSONArray()
        presets.forEach { arr.put(it.toJson()) }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, arr.toString()).apply()
    }
}
