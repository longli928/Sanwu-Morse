package com.longli.sanwumorse.ui

import android.app.WallpaperManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.View
import android.widget.ImageView
import com.longli.sanwumorse.ble.LogFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * 全局壁纸背景：取用户手机系统壁纸，预模糊后全 App 共用一份。
 *
 * 流程：系统壁纸 → 缩小 → Stack Blur → 内存缓存 + 文件缓存 → 所有页面共用。
 * - 页面切换不重复解码/模糊：结果存在单例里，Activity 只订阅同一份 StateFlow。
 * - 壁纸更换自动更新：监听 ACTION_WALLPAPER_CHANGED，收到即重算并下发。
 * - 冷启动先读文件缓存（指纹一致才用），避免首帧闪白；同时后台重算一次，
 *   指纹变了就换新图。
 * - 壁纸取不到（无壁纸 / 异常）时返回 bitmap=null，界面保留默认渐变背景。
 * - 全部图片处理在 Dispatchers.Default 上做，不占主线程。
 */
object WallpaperBackground {

    /** 一份处理结果：模糊位图（小图，ImageView 放大显示即可）+ 明暗 + 遮罩色。 */
    data class Theme(
        val bitmap: Bitmap?,
        val isDark: Boolean,
        val scrimColor: Int,
    )

    private const val CACHE_DIR = "wallpaper"
    private const val CACHE_FILE = "blur.jpg"
    private const val FINGERPRINT_FILE = "fp.txt"
    private const val BLUR_TARGET_WIDTH = 270
    private const val BLUR_RADIUS = 20

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _theme = MutableStateFlow<Theme?>(null)
    val theme: StateFlow<Theme?> = _theme.asStateFlow()

    private var initialized = false
    private var appContext: Context? = null

    private val wallpaperChangedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_WALLPAPER_CHANGED) refresh()
        }
    }

    /** Application Context 初始化一次即可（注册壁纸更换广播 + 触发首次加载）。 */
    fun init(context: Context) {
        if (initialized) return
        initialized = true
        val app = context.applicationContext
        appContext = app
        val filter = IntentFilter(Intent.ACTION_WALLPAPER_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Android 13+ 动态广播必须声明是否导出；只收系统广播，不导出。
            app.registerReceiver(
                wallpaperChangedReceiver,
                filter,
                Context.RECEIVER_NOT_EXPORTED,
            )
        } else {
            @Suppress("DEPRECATION")
            app.registerReceiver(wallpaperChangedReceiver, filter)
        }
        refresh()
    }

    /**
     * 把共用背景绑到一个 ImageView + 遮罩 View 上。
     * 有缓存时立即显示，无缓存时先显示默认渐变（布局里的 src），模糊算好后自动换上，
     * 页面切换不闪屏。onTheme 回调在主线程跑，供调用方按明暗调文字颜色。
     */
    fun observe(
        scope: CoroutineScope,
        imageView: ImageView,
        scrimView: View,
        onTheme: ((isDark: Boolean) -> Unit)? = null,
    ) {
        scope.launch {
            theme.collect { t ->
                if (t == null) return@collect
                if (t.bitmap != null) imageView.setImageBitmap(t.bitmap)
                scrimView.setBackgroundColor(t.scrimColor)
                onTheme?.invoke(t.isDark)
            }
        }
    }

    /** 重新计算（换壁纸广播 / 手动调用），后台线程跑。 */
    fun refresh() {
        val app = appContext ?: return
        scope.launch { _theme.value = compute(app) }
    }

    private suspend fun compute(app: Context): Theme = withContext(Dispatchers.Default) {
        val cacheDir = File(app.cacheDir, CACHE_DIR).apply { mkdirs() }
        val cacheFile = File(cacheDir, CACHE_FILE)
        val fpFile = File(cacheDir, FINGERPRINT_FILE)

        // 1) 先把当前壁纸画成小图（一次绘制，很便宜），算指纹。
        val small = loadWallpaperSmall(app) ?: return@withContext Theme(
            bitmap = null,
            isDark = false, // 取不到壁纸用天蓝默认背景，是浅色，按浅色配文字
            scrimColor = Glass.scrimColor(isDark = false),
        )
        val fingerprint = fingerprint(small)

        // 2) 指纹一致 → 直接用文件缓存，不重新模糊。
        if (fpFile.exists() && cacheFile.exists() &&
            runCatching { fpFile.readText() }.getOrNull() == fingerprint
        ) {
            val cached = runCatching {
                BitmapFactory.decodeFile(cacheFile.absolutePath)
            }.getOrNull()
            if (cached != null) {
                val lum = BlurUtil.averageLuminance(cached)
                val isDark = lum < 0.45f
                LogFile.append("壁纸：用文件缓存，亮度 ${"%.2f".format(lum)}，${if (isDark) "深色" else "浅色"}")
                return@withContext Theme(cached, isDark, Glass.scrimColor(isDark))
            }
        }

        // 3) 指纹变了 / 无缓存 → 模糊 + 写缓存。
        val blurred = BlurUtil.stackBlur(small, BLUR_RADIUS)
        runCatching {
            FileOutputStream(cacheFile).use { out ->
                blurred.compress(Bitmap.CompressFormat.JPEG, 85, out)
            }
            fpFile.writeText(fingerprint)
        }
        val lum = BlurUtil.averageLuminance(blurred)
        val isDark = lum < 0.45f
        LogFile.append("壁纸：已模糊，亮度 ${"%.2f".format(lum)}，${if (isDark) "深色" else "浅色"}")
        Theme(blurred, isDark, Glass.scrimColor(isDark))
    }

    /** 把系统壁纸画成小图（宽约 270px）；取不到壁纸返回 null（用天蓝默认背景）。 */
    private fun loadWallpaperSmall(app: Context): Bitmap? {
        val drawable = runCatching {
            WallpaperManager.getInstance(app).drawable
        }.getOrNull()
        if (drawable == null) {
            LogFile.append("壁纸：取不到系统壁纸（getDrawable 返回 null），用天蓝默认背景")
            return null
        }
        val iw = drawable.intrinsicWidth
        val ih = drawable.intrinsicHeight
        LogFile.append("壁纸：${drawable.javaClass.simpleName}，原始尺寸 ${iw}x${ih}")
        return runCatching {
            if (iw > 0 && ih > 0) {
                val scale = BLUR_TARGET_WIDTH.toFloat() / iw
                val targetH = maxOf(1, (ih * scale).toInt())
                drawToBitmap(drawable, BLUR_TARGET_WIDTH, targetH)
            } else {
                // intrinsic 尺寸拿不到（部分主题壁纸 / 系统壁纸会这样）：
                // 按屏幕尺寸画出来再缩到 270 宽，而不是直接放弃。
                val metrics = app.resources.displayMetrics
                val full = drawToBitmap(
                    drawable,
                    metrics.widthPixels,
                    metrics.heightPixels,
                ) ?: return@runCatching null
                BlurUtil.downscaleToWidth(full, BLUR_TARGET_WIDTH)
            }
        }.getOrNull().also {
            if (it == null) {
                LogFile.append("壁纸：画位图失败，用天蓝默认背景")
            } else {
                LogFile.append("壁纸：小图 ${it.width}x${it.height}")
            }
        }
    }

    /** 把 drawable 按指定尺寸画成位图（intrinsic 尺寸无效时也可用显式 bounds 画）。 */
    private fun drawToBitmap(drawable: Drawable, w: Int, h: Int): Bitmap? {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        drawable.setBounds(0, 0, w, h)
        drawable.draw(canvas)
        return bmp
    }

    /** 指纹：小图采样像素的简易哈希，供判断壁纸是否换过。 */
    private fun fingerprint(bitmap: Bitmap): String {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        var hash = 17L
        val step = maxOf(1, pixels.size / 64)
        var i = 0
        while (i < pixels.size) {
            hash = hash * 31 + (pixels[i] and 0xffffff)
            i += step
        }
        return "${w}x$h:$hash"
    }
}
