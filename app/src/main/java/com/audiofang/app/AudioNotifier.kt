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
import android.util.Log
import android.util.LruCache
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.media3.common.Player
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList

/**
 * 播放通知。
 *
 * 分工：媒体语义（会话 token、标题副标题、动作按钮、锁屏联动）交回系统模板；
 * 自绘部分只有进度条本体与 12 个点击区 —— 这是 RemoteViews 能做到的极限，
 * 它只能派发点击，拖动事件不会送到应用进程，所以通知里不可能有可拖滑条。
 *
 * 封面走 setLargeIcon：系统媒体模板把 largeIcon 当专辑封面画，比我们自己塞 ImageView 更可靠。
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
        const val ACTION_SEEK = "com.audiofang.app.action.SEEK"
        const val EXTRA_ZONE = "zone"
        const val ZONES = 12
        private const val TAG = "AudioNotifier"
    }

    private val artCache = LruCache<String, Bitmap>(24)
    private var placeholder: Bitmap? = null
    private var lastUri: String? = null

    init { ensureChannel() }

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
            setInt(R.id.notifProgress, "setMax", if (dur > 0) dur.toInt() else 0)
            setInt(R.id.notifProgress, "setProgress", pos.toInt())
            setTextViewText(R.id.notifTime, if (dur > 0)
                AudioLibrary.clockText(pos) + " / " + AudioLibrary.clockText(dur) else "")
            for (i in 0 until ZONES) {
                setOnClickPendingIntent(
                    zoneId(i),
                    pi(ACTION_SEEK, 100 + i, EXTRA_ZONE, i)
                )
            }
        }

        // 只用 javap 确认存在的成员：DecoratedMediaCustomViewStyle 继承 MediaStyle，
        // 提供 setShowActionsInCompactView / setMediaSession，没有公开的内容高度设置
        val style = androidx.media.app.NotificationCompat.DecoratedMediaCustomViewStyle()
            .setShowActionsInCompactView(0, 1, 2)
        runCatching { style.setMediaSession(session.sessionCompatToken) }
            .onFailure { Log.w(TAG, "session token unavailable: ${it.message}") }

        val n = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_audio)
            .setContentTitle(title)
            .setContentText(if (dur > 0) AudioLibrary.clockText(pos) + " / " + AudioLibrary.clockText(dur) else sub)
            .setSubText(AudioLibrary.platformLabel(AudioLibrary.FAV))
            .setStyle(style)
            .setCustomContentView(views)
            .setCustomBigContentView(views)
            .addAction(R.drawable.ic_skip_previous, "上一曲", pi(ACTION_PREV, 11, null, 0))
            .addAction(if (p.isPlaying) R.drawable.ic_pause else R.drawable.ic_play, "播放/暂停", pi(ACTION_TOGGLE, 12, null, 0))
            .addAction(R.drawable.ic_skip_next, "下一曲", pi(ACTION_NEXT, 13, null, 0))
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

    private fun zoneId(i: Int): Int = when (i) {
        0 -> R.id.notifZ0;   1 -> R.id.notifZ1;   2 -> R.id.notifZ2;   3 -> R.id.notifZ3
        4 -> R.id.notifZ4;   5 -> R.id.notifZ5;   6 -> R.id.notifZ6;   7 -> R.id.notifZ7
        8 -> R.id.notifZ8;   9 -> R.id.notifZ9;   10 -> R.id.notifZ10; else -> R.id.notifZ11
    }

    private fun pi(action: String, code: Int, extra: String?, value: Int): PendingIntent {
        val i = Intent(action).setPackage(ctx.packageName)
        if (extra != null) i.putExtra(extra, value)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        return PendingIntent.getBroadcast(ctx, code, i, flags)
    }

    private fun openApp(): PendingIntent {
        val i = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        // minSdk 29，Android 12 起必须显式声明可变性；这里不需要回写 extras
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getActivity(ctx, 20, i, flags)
    }

    private fun loadArtwork(uri: Uri?): Bitmap? {
        if (uri == null) return placeholderBitmap()
        val key = uri.toString()
        artCache.get(key)?.let { return it }
        val bmp = runCatching {
            if (uri.scheme == "file") BitmapFactory.decodeFile(uri.path)
            else {
                val conn = java.net.URL(key).openConnection() as java.net.HttpURLConnection
                CoverStore.applyReferer(conn, key)
                conn.connectTimeout = 6_000
                conn.readTimeout = 10_000
                val bytes = conn.inputStream.use { it.readBytes() }
                conn.disconnect()
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
        }.onFailure { Log.w(TAG, "artwork failed for $key: ${it.message}") }.getOrNull()
        if (bmp == null) {
            if (lastUri != key) {
                lastUri = key
                Thread {
                    val again = runCatching { CoverStore.fetchNow(ctx, key) }.getOrNull()
                    if (again != null) { artCache.put(key, again); refresh() }
                }.start()
            }
            return placeholderBitmap()
        }
        artCache.put(key, bmp)
        return bmp
    }

    private fun placeholderBitmap(): Bitmap? {
        placeholder?.let { return it }
        return runCatching {
            val s = 256
            val b = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
            val c = Canvas(b)
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            p.shader = LinearGradient(0f, 0f, s.toFloat(), s.toFloat(),
                intArrayOf(0xFF2B53C9.toInt(), 0xFF0E8F86.toInt()), null, Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, s.toFloat(), s.toFloat(), p)
            p.shader = null
            p.color = 0xFFFFFFFF.toInt()
            val widths = floatArrayOf(0.09f, 0.055f, 0.12f, 0.06f, 0.09f)
            val heights = floatArrayOf(0.34f, 0.58f, 0.80f, 0.50f, 0.30f)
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
