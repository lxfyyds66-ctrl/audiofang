package com.audiofang.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.LruCache
import android.util.Log
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
// 两个 NotificationCompat 同名不同包：Builder 用 core 的，媒体样式用 media 的，
// 所以给后者起别名，避免无限定名引用
import androidx.media.app.NotificationCompat as MediaNotificationCompat
import androidx.media3.common.Player
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList

/**
 * 自定义播放通知。
 *
 * 为什么要自己写：Media3 默认通知在部分定制 ROM（实测 OriginOS）上不显示封面、也没有进度线，
 * 而 media3-session 整个 jar 里根本没有 ProgressStyle/setProgress/ProgressBar 的引用，
 * 说明默认实现压根没打算画。这里用 DecoratedMediaCustomViewStyle：
 * 既保留媒体会话（锁屏与系统媒体控制仍走 MediaSession），又能塞自己的 RemoteViews。
 *
 * 同时保留三个 addAction：折叠态与不支持自定义视图的场景仍有标准按钮。
 * 进度是纯静态 ProgressBar，靠服务里每秒调一次 onUpdateNotification 推前。
 */
class AudioNotifier(
    private val ctx: Context,
    private val refresh: () -> Unit
) : MediaNotification.Provider {

    companion object {
        const val CHANNEL_ID = "audiofang_playback"
        const val NOTIFICATION_ID = 0x5AF01
        const val ACTION_PREV = "com.audiofang.app.action.PREV"
        const val ACTION_TOGGLE = "com.audiofang.app.action.TOGGLE"
        const val ACTION_NEXT = "com.audiofang.app.action.NEXT"
        private const val TAG = "AudioNotifier"
    }

    private val artCache = LruCache<String, Bitmap>(16)
    private var placeholder: Bitmap? = null

    init {
        ensureChannel()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "播放控制", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "音频坊播放时的控制通知"
                        setShowBadge(false)
                        lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    }
                )
            }
        }
    }

    override fun handleCustomCommand(session: MediaSession, action: String, extras: Bundle): Boolean = false

    override fun createNotification(
        session: MediaSession,
        mediaButtons: ImmutableList<CommandButton>,
        actionFactory: MediaNotification.ActionFactory,
        callback: MediaNotification.Provider.Callback
    ): MediaNotification {
        val p = session.player
        val meta = p.currentMediaItem?.mediaMetadata
        val title = meta?.title?.toString()?.takeIf { it.isNotBlank() } ?: "音频坊"
        val dur = p.duration.coerceAtLeast(0L)
        val pos = p.currentPosition.coerceAtLeast(0L)
        val sub = if (dur > 0) AudioLibrary.clockText(pos) + " / " + AudioLibrary.clockText(dur)
                  else if (p.mediaItemCount > 0) "共 " + p.mediaItemCount + " 首" else "未在播放"

        val art = loadArtwork(meta?.artworkUri)

        val views = RemoteViews(ctx.packageName, R.layout.notif_audio).apply {
            setTextViewText(R.id.notifTitle, title)
            setTextViewText(R.id.notifSubtitle, sub)
            setTextViewText(R.id.notifTime, if (dur > 0)
                AudioLibrary.clockText(pos) + " / " + AudioLibrary.clockText(dur) else "")
            setProgressBarInt(R.id.notifProgress, if (dur > 0) ((pos * 100) / dur).toInt().coerceIn(0, 100) else 0)
            setImageViewResource(R.id.notifPlay, if (p.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
            art?.let { setImageViewBitmap(R.id.notifArt, it) }
            setOnClickPendingIntent(R.id.notifPrev, pi(ACTION_PREV, 11))
            setOnClickPendingIntent(R.id.notifPlay, pi(ACTION_TOGGLE, 12))
            setOnClickPendingIntent(R.id.notifNext, pi(ACTION_NEXT, 13))
            setOnClickPendingIntent(R.id.notifArt, openApp())
            setOnClickPendingIntent(R.id.notifTitle, openApp())
        }

        // 样式本身只负责"媒体通知"语义（会话、折叠按钮、取消键），
        // 自定义视图要从 core 的 Builder.setCustomContentView 系列注入
        val style = MediaNotificationCompat.DecoratedMediaCustomViewStyle()
            .setShowActionsInCompactView(0, 1, 2)
        runCatching { style.setMediaSession(session.sessionCompatToken) }
            .onFailure { android.util.Log.w("AudioNotifier", "session token unavailable: ${it.message}") }

        val n = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_audio)
            .setContentTitle(title)
            .setContentText(sub)
            .setStyle(style)
            .setCustomContentView(views)
            .setCustomBigContentView(views)
            .addAction(R.drawable.ic_skip_previous, "上一曲", pi(ACTION_PREV, 11))
            .addAction(if (p.isPlaying) R.drawable.ic_pause else R.drawable.ic_play, "播放/暂停", pi(ACTION_TOGGLE, 12))
            .addAction(R.drawable.ic_skip_next, "下一曲", pi(ACTION_NEXT, 13))
            .setContentIntent(openApp())
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .apply { if (art != null) setLargeIcon(art) }
            .build()

        return MediaNotification(NOTIFICATION_ID, n)
    }

    /** RemoteViews 没有公开的类型安全进度接口，反射调 ProgressBar.setProgress(int)。 */
    private fun RemoteViews.setProgressBarInt(id: Int, value: Int) {
        runCatching { setInt(id, "setProgress", value) }
    }

    private fun pi(action: String, code: Int): PendingIntent {
        val i = Intent(action).setPackage(ctx.packageName)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        return PendingIntent.getBroadcast(ctx, code, i, flags)
    }

    private fun openApp(): PendingIntent {
        val i = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        return PendingIntent.getActivity(ctx, 20, i, flags)
    }

    private fun loadArtwork(uri: Uri?): Bitmap? {
        if (uri == null) return placeholderBitmap()
        val key = uri.toString()
        artCache.get(key)?.let { return it }
        val bmp = runCatching {
            if (uri.scheme == "file") BitmapFactory.decodeFile(uri.path)
            else {
                val conn = java.net.URL(uri.toString()).openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 5_000
                conn.readTimeout = 8_000
                val bytes = conn.inputStream.use { it.readBytes() }
                conn.disconnect()
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
        }.onFailure { Log.w(TAG, "artwork failed: ${it.message}") }.getOrNull()
        if (bmp == null) {
            // 首次取不到时异步补一次，成功后让服务重发通知
            Thread {
                runCatching {
                    val retry = if (uri.scheme == "file") BitmapFactory.decodeFile(uri.path) else null
                    if (retry != null) { artCache.put(key, retry); refresh() }
                }
            }.start()
            return placeholderBitmap()
        }
        artCache.put(key, bmp)
        return bmp
    }

    /** 没有封面时画一张品牌色波形占位图，避免通知栏露出系统默认机器人图标。 */
    private fun placeholderBitmap(): Bitmap? {
        placeholder?.let { return it }
        return runCatching {
            val s = 192
            val b = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
            val c = Canvas(b)
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            p.shader = LinearGradient(0f, 0f, s.toFloat(), s.toFloat(),
                intArrayOf(0xFF2B53C9.toInt(), 0xFF0E8F86.toInt()), null, Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, s.toFloat(), s.toFloat(), p)
            p.shader = null
            p.color = 0xFFFFFFFF.toInt()
            val widths = floatArrayOf(0.10f, 0.06f, 0.13f, 0.07f, 0.10f)
            val heights = floatArrayOf(0.34f, 0.56f, 0.78f, 0.50f, 0.30f)
            var x = s * 0.16f
            for (i in widths.indices) {
                val h = s * heights[i]
                val w = s * widths[i] * 0.5f
                c.drawRoundRect(x, (s - h) / 2, x + w, (s + h) / 2, w / 2, w / 2, p)
                x += w * 2.4f
            }
            b
        }.getOrNull()?.also { placeholder = it }
    }
}
