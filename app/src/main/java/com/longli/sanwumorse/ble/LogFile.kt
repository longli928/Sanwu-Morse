package com.longli.sanwumorse.ble

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 日志同时写文件，方便把完整日志导出来给 Rin 看。
 *
 * 每次启动 App 建一个新文件：
 *   <App 专属目录>/logs/sanwu-morse-yyyyMMdd-HHmmss.log
 * （getExternalFilesDir，文件管理器里在 Android/data/com.longli.sanwumorse/files/logs/；
 * 也可以直接点主页的“导出日志”分享出去。只留最近 5 个旧文件。）
 *
 * 屏幕上的日志只留最近 8000 字、关 App 就没；文件里的带时间戳，是全量。
 */
object LogFile {

    private var file: File? = null
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val nameFormat = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)

    fun init(context: Context) {
        if (file != null) return
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(base, "logs").apply { mkdirs() }
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(5)
            ?.forEach { runCatching { it.delete() } }
        file = File(dir, "sanwu-morse-${nameFormat.format(Date())}.log")
        append("=== 日志开始 ${Date()} ===")
    }

    fun currentFile(): File? = file

    @Synchronized
    fun append(line: String) {
        val f = file ?: return
        try {
            f.appendText("[${timeFormat.format(Date())}] $line\n")
        } catch (_: Exception) {
            // 写文件失败不影响主流程，也不刷屏。
        }
    }

    /** 分享当前日志文件的 Intent（FileProvider）；没有文件时返回 null。 */
    fun shareIntent(context: Context): Intent? {
        val f = file ?: return null
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            f,
        )
        return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}
