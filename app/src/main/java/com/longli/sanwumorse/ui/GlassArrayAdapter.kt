package com.longli.sanwumorse.ui

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.TextView
import com.longli.sanwumorse.R

/**
 * 毛玻璃列表项适配器（设备列表 / 已保存模式列表共用）。
 *
 * 与 android.R.layout.simple_list_item_1 的用法完全一致，
 * 只是条目布局换成玻璃 Chip（res/layout/list_item_glass.xml），
 * 文字颜色跟随壁纸明暗走（深壁纸暖白字，浅壁纸墨字）。
 */
class GlassArrayAdapter(context: Context) :
    ArrayAdapter<String>(context, R.layout.list_item_glass, mutableListOf<String>()) {

    private var darkText = false

    fun setDarkText(dark: Boolean) {
        if (darkText != dark) {
            darkText = dark
            notifyDataSetChanged()
        }
    }

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = super.getView(position, convertView, parent)
        (view.findViewById<TextView>(android.R.id.text1))?.setTextColor(
            Glass.textPrimary(darkText),
        )
        return view
    }
}
