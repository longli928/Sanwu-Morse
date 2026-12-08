package com.longli.sanwumorse.ui

import android.graphics.Color
import android.view.WindowManager
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.longli.sanwumorse.R

/**
 * 毛玻璃组件库（View 体系实现）。
 *
 * 注意：全局壁纸已经预先模糊，玻璃控件不再重复模糊壁纸——
 * 玻璃效果只由半透明填充 + 白色半透明描边 + 顶部渐变高光 + 柔和阴影构成，
 * 这样既轻量，列表滚动和进度条拖动也不卡。
 *
 * 本文件只放需要按壁纸明暗动态算的部分（文字色、遮罩色、弹窗样式）；
 * 卡片 / 按钮 / 输入框 / Chip / 拉条的静态玻璃背景在 res/drawable 里，
 * 布局里直接引用。
 *
 * 视觉：现代极简新中式——墨色、竹青、古雅金点缀，克制，不抢壁纸。
 * （用户说明：需求里提到的 ShiWen 品牌色是复制来的，不用；用这套新中式配色。）
 */
object Glass {

    /** 墨色：浅色壁纸上的主文字色。 */
    const val INK = 0xFF23282B.toInt()
    /** 墨色次要文字。 */
    const val INK_SOFT = 0xFF4A5257.toInt()
    /** 暖白：深色壁纸上的主文字色。 */
    const val PAPER = 0xFFF5F2EA.toInt()
    /** 暖白次要文字。 */
    const val PAPER_SOFT = 0xFFD8D5CC.toInt()
    /** 竹青：主强调色（按钮、进度、选中态）。 */
    const val BAMBOO = 0xFF5B7A5E.toInt()
    /** 古雅金：次要强调色（重要操作点缀）。 */
    const val GOLD = 0xFFB89B6A.toInt()

    /** 主文字色：按壁纸明暗取墨色 / 暖白。 */
    fun textPrimary(isDark: Boolean): Int = if (isDark) PAPER else INK

    /** 次要文字色。 */
    fun textSecondary(isDark: Boolean): Int = if (isDark) PAPER_SOFT else INK_SOFT

    /** 输入框提示文字色。 */
    fun textHint(isDark: Boolean): Int =
        if (isDark) Color.argb(0x99, 0xD8, 0xD5, 0xCC) else Color.argb(0x99, 0x4A, 0x52, 0x57)

    /**
     * 壁纸上的遮罩色：亮壁纸压一层黑（保证文字可读），暗壁纸提一层白（抬亮玻璃）。
     * 遮罩盖在壁纸和内容之间，不盖文字。
     * 2026-12-08 提亮：亮壁纸黑遮罩 0x40 -> 0x22，暗壁纸白遮罩 0x24 -> 0x30。
     */
    fun scrimColor(isDark: Boolean): Int =
        if (isDark) Color.argb(0x30, 0xFF, 0xFF, 0xFF) else Color.argb(0x22, 0x00, 0x00, 0x00)

    /** 给 AlertDialog 换上毛玻璃弹窗背景（圆角 24dp、浅色高透，保证文字可读）。 */
    fun styleDialog(dialog: AlertDialog) {
        val window = dialog.window ?: return
        window.setBackgroundDrawable(
            ContextCompat.getDrawable(dialog.context, R.drawable.glass_dialog),
        )
        val params = window.attributes
        params.dimAmount = 0.35f
        window.attributes = params
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
    }
}
