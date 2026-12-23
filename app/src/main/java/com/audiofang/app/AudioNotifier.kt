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
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.LruCache
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.media.app.NotificationCompat as MediaNotificationCompat
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList

/**
 * 播放通知。
 *
 * 为什么要自绘这一层：实测在 OriginOS 上，交回 Media3 默认 provider（v1.5.9）之后通知只剩
 * 三个标准按钮，既没有进度线也没有封面；而 v1.5.7/1.5.8 自绘层在时进度线是画出来的。
 * 也就是说系统媒体卡片会不会给进度线由 ROM 决定，应用能确定控制的只有自己那层视图。
 * 所以这里两条路同时铺：
 *   - 自绘内容视图：封面、进度条、时间、五个按钮（含 ±15 秒）
 *   - MediaStyle + sessionCompatToken：保住锁屏控件与系统媒体控制
 *
 * 封面一律内联成 Bitmap（setImageViewBitmap / setLargeIcon），不传 URI：
 * system_server 没有权限打开本应用私有目录，file:// 必然取不到图。
 */
class AudioNotifier(private val ctx: Context) : MediaNotification.Provider {

    companion object {
        const val CHANNEL_ID = "audiofang_playback"
        const val NOTIFICATION_ID = 0x5AF01
        private const val TAG = "AudioNotifier"
    }

    private val artCache = LruCache<String, Bitmap>(12)
    private var placeholder: Bitmap? = null

    init {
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

    override fun handleCustomCommand(session: MediaSession, action: String, args: Bundle): Boolean = false

    override fun createNotification(
        session: MediaSession,
        mediaButtons: ImmutableList<CommandButton>,
        actionFactory: MediaNotification.ActionFactory,
        callback: MediaNotification.Provider.Callback
    ): MediaNotification {
        val p = session.player
        val meta = p.currentMediaItem?.mediaMetadata
        val title = meta?.title?.toString()?.takeIf { it.isNotBlank() } ?: "音频坊"
        val dur = if (p.duration > 0) p.duration else 0L
        val pos = p.currentPosition.coerceAtLeast(0L)

        val art = artwork(meta, title)

        val views = RemoteViews(ctx.packageName, R.layout.notif_audio).apply {
            setTextViewText(R.id.notifTitle, title)
            setTextViewText(R.id.notifTime,
                if (dur > 0) AudioLibrary.clockText(pos) + " / " + AudioLibrary.clockText(dur)
                else AudioLibrary.clockText(pos))
            setInt(R.id.notifProgress, "setMax", if (dur > 0) dur.toInt() else 100)
            setInt(R.id.notifProgress, "setProgress",
                if (dur > 0) pos.toInt().coerceAtMost(dur.toInt()) else 0)
            setImageViewResource(R.id.notifPlay, if (p.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
            if (art != null) setImageViewBitmap(R.id.notifArt, art)
            setOnClickPendingIntent(R.id.notifRewind, pi(AudioPlayerService.ACTION_REWIND, 31))
            setOnClickPendingIntent(R.id.notifPrev, pi(AudioPlayerService.ACTION_PREV, 32))
            setOnClickPendingIntent(R.id.notifPlay, pi(AudioPlayerService.ACTION_TOGGLE, 33))
            setOnClickPendingIntent(R.id.notifNext, pi(AudioPlayerService.ACTION_NEXT, 34))
            setOnClickPendingIntent(R.id.notifForward, pi(AudioPlayerService.ACTION_FASTFORWARD, 35))
        }

        val style = MediaNotificationCompat.MediaStyle()
            .setShowActionsInCompactView(1, 2, 3)
        runCatching { style.setMediaSession(session.sessionCompatToken) }
            .onFailure { Log.w(TAG, "session token unavailable: ${it.message}") }

        val n = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_audio)
            .setContentTitle(title)
            .setContentText(if (dur > 0)
                AudioLibrary.clockText(pos) + " / " + AudioLibrary.clockText(dur) else "音频坊播放中")
            .setStyle(style)
            .setCustomContentView(views)
            .setCustomBigContentView(views)
            .addAction(R.drawable.ic_rewind15, "后退 15 秒", pi(AudioPlayerService.ACTION_REWIND, 31))
            .addAction(R.drawable.ic_skip_previous, "上一曲", pi(AudioPlayerService.ACTION_PREV, 32))
            .addAction(if (p.isPlaying) R.drawable.ic_pause else R.drawable.ic_play, "播放或暂停",
                pi(AudioPlayerService.ACTION_TOGGLE, 33))
            .addAction(R.drawable.ic_skip_next, "下一曲", pi(AudioPlayerService.ACTION_NEXT, 34))
            .addAction(R.drawable.ic_forward15, "前进 15 秒", pi(AudioPlayerService.ACTION_FASTFORWARD, 35))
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
        return PendingIntent.getActivity(ctx, 20, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun artwork(meta: MediaMetadata?, key: String): Bitmap? {
        meta?.artworkData?.let { bytes ->
            if (bytes.isNotEmpty()) {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { return it }
            }
        }
        val cacheKey = "art:" + key
        artCache.get(cacheKey)?.let { return it }
        val bmp = meta?.artworkUri?.let { uri ->
            runCatching {
                if (uri.scheme == "file") BitmapFactory.decodeFile(uri.path)
                else {
                    val conn = java.net.URL(uri.toString()).openConnection() as java.net.HttpURLConnection
                    CoverStore.applyReferer(conn, uri.toString())
                    conn.connectTimeout = 5_000
                    conn.readTimeout = 8_000
                    val bytes = conn.inputStream.use { it.readBytes() }
                    conn.disconnect()
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                }
            }.onFailure { Log.w(TAG, "artwork load failed: ${it.message}") }.getOrNull()
        }
        if (bmp != null) {
            artCache.put(cacheKey, bmp)
            return bmp
        }
        return placeholderBitmap()
    }

    /** 没封面时给一张品牌色波形占位图，避免系统回退成安卓机器人图标。 */
    private fun placeholderBitmap(): Bitmap? {
        placeholder?.let { return it }
        return runCatching {
            val s = 192
            val b = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
            val c = Canvas(b)
            val pt = Paint(Paint.ANTI_ALIAS_FLAG)
            pt.shader = LinearGradient(0f, 0f, s.toFloat(), s.toFloat(),
                intArrayOf(0xFF2B53C9.toInt(), 0xFF0E8F86.toInt()), null, Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, s.toFloat(), s.toFloat(), pt)
            pt.shader = null
            pt.color = 0xFFFFFFFF.toInt()
            val widths = floatArrayOf(0.09f, 0.055f, 0.12f, 0.06f, 0.09f)
            val heights = floatArrayOf(0.34f, 0.58f, 0.80f, 0.50f, 0.30f)
            var x = s * 0.16f
            for (i in widths.indices) {
                val h = s * heights[i]
                val w = s * widths[i] * 0.5f
                c.drawRoundRect(x, (s - h) / 2, x + w, (s + h) / 2, w / 2, w / 2, pt)
                x += w * 2.4f
            }
            b
        }.getOrNull()?.also { placeholder = it }
    }
}
