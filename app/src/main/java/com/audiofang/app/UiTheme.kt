package com.audiofang.app

import android.content.Context
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat

/**
 * 深色模式总开关：跟随系统 / 强制浅色 / 强制深色 三档，落在 Prefs.themeMode。
 *
 * 颜色本身全部住在 values/colors.xml 与 values-night/colors.xml 里，由资源限定符自动切换，
 * 所以这里只负责"切到哪一档"和"给代码里动态 new 出来的控件取对色"。
 *
 * 为什么要有这几个 helper：renderTasks() 的 TextView 是代码里造的，吃不到布局 XML 的 style，
 * 框架默认文字色在深色背景上会发灰甚至发黑，状态行直接看不清。凡代码里现造 TextView/View，
 * 必须显式走这里取色。
 */
object UiTheme {
    const val SYSTEM = 0
    const val LIGHT = 1
    const val DARK = 2

    fun applyToApp() {
        AppCompatDelegate.setDefaultNightMode(when (Prefs.themeMode) {
            LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
            DARK -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        })
    }

    /** 三档循环：跟随系统 → 浅色 → 深色 → 跟随系统 */
    fun next(): Int = when (Prefs.themeMode) {
        SYSTEM -> LIGHT
        LIGHT -> DARK
        else -> SYSTEM
    }

    fun label(): String = "主题：" + when (Prefs.themeMode) {
        LIGHT -> "浅色"
        DARK -> "深色"
        else -> "跟随系统"
    }

    fun title(tv: TextView) {
        tv.setTextColor(color(tv.context, R.color.af_text_title))
    }

    fun body(tv: TextView) {
        tv.setTextColor(color(tv.context, R.color.af_text_body))
    }

    fun caption(tv: TextView) {
        tv.setTextColor(color(tv.context, R.color.af_text_secondary))
    }

    /** 代码里现造的输入框：正文色 + 提示色都要显式指定，缺一个深色下就看不清。 */
    fun input(e: EditText) {
        e.setTextColor(color(e.context, R.color.af_text_body))
        e.setHintTextColor(color(e.context, R.color.af_text_hint))
    }

    /** 代码里 new 出来的文本按钮吃不到主题的 buttonStyle，需要显式套同一套圆角样式。 */
    fun roundButton(b: android.widget.Button) {
        b.background = androidx.core.content.ContextCompat.getDrawable(b.context, R.drawable.bg_button)
        b.setTextColor(color(b.context, R.color.af_text_body))
        b.isAllCaps = false
        b.minimumHeight = (44 * b.context.resources.displayMetrics.density).toInt()
    }

    /** 图标按钮选中态：当前项用品牌色，其余用次要文字色。 */
    fun tintIcon(v: android.widget.ImageView, on: Boolean) {
        v.imageTintList = android.content.res.ColorStateList.valueOf(
            color(v.context, if (on) R.color.af_brand else R.color.af_text_secondary)
        )
    }

    fun divider(ctx: Context): Int = color(ctx, R.color.af_divider)

    fun window(ctx: Context): Int = color(ctx, R.color.af_window)

    private fun color(ctx: Context, res: Int): Int = ContextCompat.getColor(ctx, res)
}
