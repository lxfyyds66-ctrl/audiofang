package com.audiofang.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.media.app.NotificationCompat as MediaNotificationCompat
import androidx.media3.common.Player
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList

/**
 * 播放通知。
 *
 * 为什么必须自己按秒刷新：v1.6.0 依赖 Media3 在状态变化时重建通知，实测进度条会停在
 * 一次快照上不动。这里保留 provider（Media3 仍然负责前台服务的通知归属），
 * 同时暴露 [push] 让服务的 ticker 直接以同一 notificationId 重投，
 * 保证进度线是"活的"，不受 ROM 是否周期重建通知影响。
 *
 * MediaStyle + 会话 token 仍然设置，锁屏控件与系统媒体控制照旧可用。
 */
class AudioNotifier(private val ctx: Context) : MediaNotification.Provider {

    companion object {
        const val CHANNEL_ID = "audiofang_playback"
        const val NOTIFICATION_ID = 0x5AF01
        private const val TAG = "AudioNotifier"
    }

    private var session: MediaSession? = null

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
        this.session = session
        val built = build(session.player)
        latest = built
        return MediaNotification(NOTIFICATION_ID, built)
    }

    @SuppressLint("StaticFieldLeak")
    private var latest: Notification? = null

    /** 刷新序号：直接显示在通知里，用来判断重投到底有没有发生 */
    private var seq = 0

    /**
     * 由服务 ticker 每秒调用。
     *
     * 前台服务的通知在部分 ROM 上会忽略 NotificationManager.notify，只认
     * Service.startForeground，所以这里把最近一次构建结果交给服务，
     * 由服务侧用 startForeground 重投 —— 这才是官方支持的更新途径。
     */
    fun push(): Notification? = latest

    /** 服务调用：用 startForeground 刷新前台通知，让进度条真的会走 */
    @SuppressLint("MissingPermission")
    fun pushVia(svc: android.app.Service) {
        val s = session ?: return
        val n = runCatching { build(s.player) }.getOrNull() ?: return
        latest = n
        runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                svc.startForeground(NOTIFICATION_ID, n,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                svc.startForeground(NOTIFICATION_ID, n)
            }
        }.onFailure { Log.w(TAG, "startForeground refresh failed: ${it.message}") }
        runCatching {
            NotificationManagerCompat.from(ctx).notify(NOTIFICATION_ID, n)
        }.onFailure { Log.w(TAG, "notify refresh failed: ${it.message}") }
    }

    private fun build(p: Player): Notification {
        seq++
        val meta = p.currentMediaItem?.mediaMetadata
        val title = meta?.title?.toString()?.takeIf { it.isNotBlank() } ?: "音频坊"
        // player.duration 可能是 C.TIME_UNSET(-1)。上一版 dur<=0 时把进度直接归零、
        // 量程退回 100，表现就是"进度条永远不动"。这里三级兜底取时长。
        var dur = p.duration
        if (dur <= 0) dur = p.contentDuration   // 不可跳转内容时为 CONTENT_DURATION_UNSET(-1)
        if (dur <= 0) dur = meta?.durationMs ?: -1L
        if (dur <= 0) dur = 0L
        val pos = p.currentPosition.coerceAtLeast(0L)
        val timeText = if (dur > 0)
            AudioLibrary.clockText(pos) + " / " + AudioLibrary.clockText(dur)
        else AudioLibrary.clockText(pos)

        // OriginOS 会把 customContentView 当作通知的全部画面：v1.6.2 只放时间与 ±15 秒，
        // 结果标题、进度条、播放暂停按钮全都不见了，比 1.6.1 还差。
        // 这里恢复完整自绘，同时保留平台字段作为其他 ROM 的兜底。
        val views = RemoteViews(ctx.packageName, R.layout.notif_audio).apply {
            setTextViewText(R.id.notifTitle, title)
            setTextViewText(R.id.notifState,
                (if (p.isPlaying) "播放中" else "已暂停") + " · 刷新 #" + seq)
            setTextViewText(R.id.notifTime, timeText)
            setInt(R.id.notifProgress, "setMax", if (dur > 0) dur.toInt() else 1000)
            setInt(R.id.notifProgress, "setProgress",
                if (dur > 0) minOf(pos, dur).toInt() else 0)
            setImageViewResource(R.id.notifPlay, if (p.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
            val artBmp = artwork(meta, title)
            if (artBmp != null) setImageViewBitmap(R.id.notifArt, artBmp)
            setOnClickPendingIntent(R.id.notifRewind, pi(AudioPlayerService.ACTION_REWIND, 31))
            setOnClickPendingIntent(R.id.notifPrev, pi(AudioPlayerService.ACTION_PREV, 32))
            setOnClickPendingIntent(R.id.notifPlay, pi(AudioPlayerService.ACTION_TOGGLE, 33))
            setOnClickPendingIntent(R.id.notifNext, pi(AudioPlayerService.ACTION_NEXT, 34))
            setOnClickPendingIntent(R.id.notifForward, pi(AudioPlayerService.ACTION_FASTFORWARD, 35))
        }

        val style = MediaNotificationCompat.MediaStyle().setShowActionsInCompactView(1, 2, 3)
        runCatching { session?.let { style.setMediaSession(it.sessionCompatToken) } }
            .onFailure { Log.w(TAG, "session token unavailable: ${it.message}") }

        return NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_audio)
            .setContentTitle(title)
            .setContentText(timeText)
            // 副标题带位置，作为"通知到底有没有被重投"的可观测证据
            .setSubText(if (p.isPlaying) "播放中 · " + timeText else "已暂停 · " + timeText)
            .setStyle(style)
            // 平台级进度：由系统渲染，随通知重投更新
            .setProgress(if (dur > 0) dur.toInt() else 0,
                         if (dur > 0) minOf(pos, dur).toInt() else 0, false)
            .setShowWhen(true)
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
            .setWhen(if (dur > 0) pos else System.currentTimeMillis())
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .build()
    }

    private val artCache = android.util.LruCache<String, android.graphics.Bitmap>(8)
    private var placeholder: android.graphics.Bitmap? = null

    /**
     * 通知封面。
     *
     * 优先级：内联 artworkData > 本地封面文件（CoverStore）> 品牌色占位图。
     * 内联字节最可靠：通知由 system_server 渲染，跨进程读应用私有目录的 file:// 没权限。
     */
    private fun artwork(meta: androidx.media3.common.MediaMetadata?, key: String): android.graphics.Bitmap? {
        meta?.artworkData?.takeIf { it.isNotEmpty() }?.let {
            android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size)?.let { b -> return b }
        }
        artCache.get(key)?.let { return it }
        // key 只有标题，平台前缀未知（PlayerPage 没往 extras 里塞平台），
        // 所以按已知平台逐个试同一个标题，命中即用。
        val bmp = runCatching {
            listOf(AudioLibrary.BILI, AudioLibrary.DOUYIN, AudioLibrary.YOUTUBE,
                   AudioLibrary.EXTRACT).asSequence().map {
                CoverStore.fileFor(ctx, CoverStore.keyFor(it, key))
            }.firstOrNull { it.exists() && it.length() > 0 }
                ?.let { android.graphics.BitmapFactory.decodeFile(it.path) }
        }.getOrNull()
        if (bmp != null) {
            artCache.put(key, bmp)
            return bmp
        }
        return placeholderBitmap()
    }

    /** 没封面时画一张品牌色波形占位图，避免露出系统默认图标。 */
    private fun placeholderBitmap(): android.graphics.Bitmap? {
        placeholder?.let { return it }
        return runCatching {
            val sz = 192
            val b = android.graphics.Bitmap.createBitmap(sz, sz, android.graphics.Bitmap.Config.ARGB_8888)
            val c = android.graphics.Canvas(b)
            val pt = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            pt.shader = android.graphics.LinearGradient(0f, 0f, sz.toFloat(), sz.toFloat(),
                intArrayOf(0xFF2B53C9.toInt(), 0xFF0E8F86.toInt()), null,
                android.graphics.Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, sz.toFloat(), sz.toFloat(), pt)
            pt.shader = null
            pt.color = 0xFFFFFFFF.toInt()
            val ws = floatArrayOf(0.09f, 0.055f, 0.12f, 0.06f, 0.09f)
            val hs = floatArrayOf(0.34f, 0.58f, 0.80f, 0.50f, 0.30f)
            var x = sz * 0.16f
            for (i in ws.indices) {
                val h = sz * hs[i]
                val w = sz * ws[i] * 0.5f
                c.drawRoundRect(x, (sz - h) / 2, x + w, (sz + h) / 2, w / 2, w / 2, pt)
                x += w * 2.4f
            }
            b
        }.getOrNull()?.also { placeholder = it }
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
}
