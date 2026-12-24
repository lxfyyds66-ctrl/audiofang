package com.audiofang.app

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.core.app.NotificationCompat

/**
 * 通知图标的统一入口。
 *
 * 卡片首行那个位置连改四轮都没变过来（带 tint 的 vector、去 tint 的 vector、
 * IconCompat 跨进程位图、按密度的位图资源 id），说明继续猜 system_server 的内部
 * 行为没有意义。这里把**两条互相独立的官方路径同时铺上**：
 *
 * 1) `setSmallIcon(资源 id)` —— 状态栏那一格走这条，Android 会把它当 alpha 蒙版重绘；
 * 2) `Notification.EXTRA_SMALL_ICON`（API 31+）—— 官方为"通知头部图标"单独开的通道，
 *    独立于 setSmallIcon 的蒙版路径，允许直接放一张位图，不做单色化处理。
 *    音乐类应用首行那个彩色图标走的就是它。前四轮一次都没碰过这个 API，
 *    这很可能就是四轮全空的原因：一直在改 A 通道，而首行读的是 B 通道。
 */
object AppIcon {
    private const val TAG = "AppIcon"
    private var cache: Bitmap? = null

    /** 系统给的 app 图标（与桌面同源），渲染成位图 */
    fun bitmap(ctx: Context): Bitmap? {
        cache?.let { return it }
        return runCatching {
            val d = ctx.packageManager.getApplicationIcon(ctx.packageName)
            val sz = 96
            val bmp = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            d.setBounds(0, 0, sz, sz)
            d.draw(c)
            bmp
        }.getOrNull()?.also { cache = it }
    }

    /** 系统返回的 drawable 实际类型，自检面板要把它显示出来 */
    fun kind(ctx: Context): String = runCatching {
        ctx.packageManager.getApplicationIcon(ctx.packageName).javaClass.simpleName
    }.getOrDefault("取不到")

    /**
     * 尝试给通知挂上头部图标（API 31+ 的 EXTRA_SMALL_ICON）。
     *
     * 必须说清这是**探针不是方案**：常量 `Notification.EXTRA_SMALL_ICON` 是公开的，
     * 但写入它的 `Notification.Builder.setOptions` / `Notification.options` 在
     * android-34 的 SDK stub 里查不到（javap 实测），属 @hide，第三方应用没有正规入口。
     * 这里用反射试一次：命中就顺带解决首行彩色图标，命中不了也不影响任何既有行为。
     * 不再把它当成"官方通道"来依赖——上一版就是这么写错的。
     */
    fun withHeadIcon(n: Notification, ctx: Context): Notification {
        if (Build.VERSION.SDK_INT < 31) return n
        val ic = bitmap(ctx) ?: return n
        runCatching {
            val f = Notification::class.java.getField("options")
            val opt = (f.get(n) as? Bundle) ?: Bundle()
            opt.putParcelable(
                Notification.EXTRA_SMALL_ICON,
                android.graphics.drawable.Icon.createWithBitmap(ic)
            )
            f.set(n, opt)
        }.onFailure { Log.w(TAG, "head icon probe unavailable: ${it.message}") }
        return n
    }
}
