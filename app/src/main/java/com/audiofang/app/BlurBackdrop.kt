package com.audiofang.app

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.view.Gravity
import android.view.View
import androidx.core.content.ContextCompat

/**
 * 一次性预渲染的静态模糊背景。
 *
 * 做法：先在很小的画布上画渐变 + 两团柔和色斑 + 几根波形，然后用双线性放大当作模糊
 * （放大本身就是低通滤波，效果等同高斯糊但成本恒定），最后把半透明叠加层直接合成进这张图。
 *
 * 为什么不每帧真模糊：真做 RenderScript/高斯要逐帧重算，而背景是静态的，一次烘焙完事；
 * 也避免在低配机上掉帧。整张图只生成一次并按 (尺寸, 深浅模式) 缓存，主题切档时键变了才重算。
 *
 * 尺寸刻意取小边 320 而不是全屏像素：1080x2400 的 ARGB_8888 要 10MB，320 宽只有约 0.3MB，
 * 反正它要被拉伸铺满，糊得更彻底，视觉无差别。
 *
 * 对比度是硬要求：叠加层用 af_scrim（浅色 70% 不透明、深色 85% 不透明）压住底色，
 * 保证正文文字仍然远高于 WCAG AA。
 */
object BlurBackdrop {
    private var cache: BitmapDrawable? = null
    private var cacheKey: String? = null

    fun drawable(ctx: Context): BitmapDrawable {
        val dm = ctx.resources.displayMetrics
        val night = (ctx.resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val key = "${dm.widthPixels}x${dm.heightPixels}:$night"
        cache?.let { if (key == cacheKey) return it }

        val long = 320
        val w: Int
        val h: Int
        if (dm.widthPixels >= dm.heightPixels) { w = long; h = (long * dm.heightPixels / dm.widthPixels).coerceAtLeast(64) }
        else { h = long; w = (long * dm.widthPixels / dm.heightPixels).coerceAtLeast(64) }

        val small = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(small)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)

        p.shader = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(),
            intArrayOf(
                ContextCompat.getColor(ctx, R.color.af_blur_base_a),
                ContextCompat.getColor(ctx, R.color.af_blur_base_b)
            ), floatArrayOf(0f, 1f), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)

        p.shader = null
        p.color = ContextCompat.getColor(ctx, R.color.af_blur_blob_a)
        c.drawCircle(w * 0.18f, h * 0.16f, w * 0.42f, p)
        p.color = ContextCompat.getColor(ctx, R.color.af_blur_blob_b)
        c.drawCircle(w * 0.86f, h * 0.78f, w * 0.46f, p)

        p.color = ContextCompat.getColor(ctx, R.color.af_blur_blob_a)
        val barW = w * 0.035f
        var x = w * 0.20f
        var i = 0
        while (x < w * 0.82f) {
            val amp = (0.06f + 0.10f * Math.abs(Math.sin((i + 1) * 0.9)).toFloat())
            c.drawRoundRect(x, h * (0.5f - amp), x + barW, h * (0.5f + amp), barW / 2, barW / 2, p)
            x += barW * 2.2f
            i++
        }

        val big = Bitmap.createScaledBitmap(small, w * 3, h * 3, true)
        small.recycle()

        val c2 = Canvas(big)
        c2.drawColor(ContextCompat.getColor(ctx, R.color.af_scrim))

        return BitmapDrawable(ctx.resources, big).apply {
            gravity = Gravity.FILL
            isFilterBitmap = true
        }.also { cache = it; cacheKey = key }
    }

    /** 给已经存在的 Activity 直接贴背景；新起的由 AudioFangApp 的生命周期回调负责。 */
    fun attach(a: Activity) {
        val content = a.findViewById<View>(android.R.id.content) ?: return
        content.background = drawable(a)
    }
}
