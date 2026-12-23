package com.audiofang.app

import android.annotation.SuppressLint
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
import androidx.core.app.NotificationManagerCompat
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList
import androidx.media.app.NotificationCompat as MediaNotificationCompat

/**
 * 播放通知。
 *
 * v1.6.5 按用户截图的三个实测问题重做：
 *
 * 1) 左侧图标还是系统默认 —— 因为 v1.6.3/1.6.4 的 build() **从来没调用 setLargeIcon**，
 *    只往自绘 ImageView 塞图，系统卡片那一格自然回落成默认。
 *    现在始终设 largeIcon，兜底顺序：视频封面 → 本应用图标（与桌面同步）→ 品牌色波形图。
 *
 * 2) 时间恒为 0:00 —— 部分实现里 player.currentPosition 长时间回报同一个值，
 *    直接用它就会钉在起点。现在用锚点法：回报值有变化就以它为准并重置锚点，
 *    回报卡住时用墙钟推进。另外把 when 设成"此刻减去已播位置"并开启系统计时器，
 *    SystemUI 可自行推进显示，不完全依赖应用重投。
 *
 * 3) 刷新序号在相隔 7 分钟的两张截图里都停在 #5 —— 两个原因：
 *    postDelayed 被写在 try 分支里，onUpdateNotification 一抛异常就再也不排期；
 *    且循环里每秒重复调 startForeground，而前台通知的归属本就由 MediaSessionService 掌握。
 *    现在排期移到判定之外，循环只做 notify。
 */
class AudioNotifier(private val ctx: Context) : MediaNotification.Provider {

    companion object {
        const val CHANNEL_ID = "audiofang_playback"
        const val NOTIFICATION_ID = 0x5AF01
        private const val TAG = "AudioNotifier"
    }

    private var session: MediaSession? = null
    private var latest: Notification? = null
    private val artCache = LruCache<String, Bitmap>(8)
    private var iconCache: Bitmap? = null
    private var placeholder: Bitmap? = null

    /** 通知构建次数，显示在卡片上，让"有没有在刷新"成为可见事实 */
    var seq = 0
        private set

    // 进度锚点：播放器不回报位置变化时按墙钟推算，避免进度钉在 0
    private var anchorWall = 0L
    private var anchorPos = 0L
    private var lastRaw = -1L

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

    /**
     * 服务 ticker 每秒调用：只做 notify。
     *
     * startForeground 由 MediaSessionService 自己在建立前台服务时调用过一次，
     * 循环里每秒重复调用在真机上会让刷新停在第 5 次左右（v1.6.4 截图证据）。
     */
    @SuppressLint("MissingPermission")  // 清单已声明 POST_NOTIFICATIONS
    fun push() {
        val s = session ?: return
        val n = runCatching { build(s.player) }.getOrNull() ?: return
        latest = n
        runCatching { NotificationManagerCompat.from(ctx).notify(NOTIFICATION_ID, n) }
            .onFailure { Log.w(TAG, "notify failed: ${it.message}") }
    }

    /**
     * 播放位置。player.currentPosition 在某些链路上会长时间回报同一个值（含 0），
     * 直接用它通知就永远显示 0:00。回报有变化时以它为准，卡住时用墙钟推进。
     */
    fun position(p: Player): Long {
        val now = System.currentTimeMillis()
        val raw = runCatching { p.currentPosition }.getOrDefault(-1L)
        if (!p.isPlaying) {
            if (raw >= 0) { anchorWall = now; anchorPos = raw; lastRaw = raw }
            return anchorPos
        }
        if (raw >= 0 && raw != lastRaw) {
            anchorWall = now; anchorPos = raw; lastRaw = raw
            return raw
        }
        return anchorPos + (now - anchorWall)
    }

    private fun build(p: Player): Notification {
        seq++
        val meta = p.currentMediaItem?.mediaMetadata
        val title = meta?.title?.toString()?.takeIf { it.isNotBlank() } ?: "音频坊"
        var dur = p.duration
        if (dur <= 0) dur = p.contentDuration
        if (dur <= 0) dur = meta?.durationMs ?: -1L
        if (dur <= 0) dur = 0L
        val pos = position(p).coerceAtLeast(0L)
        val posCapped = if (dur > 0) minOf(pos, dur) else pos
        val timeText = if (dur > 0)
            AudioLibrary.clockText(posCapped) + " / " + AudioLibrary.clockText(dur)
        else AudioLibrary.clockText(posCapped)

        val art = artwork(meta, title) ?: appIconBitmap() ?: placeholderBitmap()

        val views = RemoteViews(ctx.packageName, R.layout.notif_audio).apply {
            setTextViewText(R.id.notifTitle, title)
            setTextViewText(R.id.notifState,
                (if (p.isPlaying) "播放中" else "已暂停") + " · 刷新 #" + seq)
            setTextViewText(R.id.notifTime, timeText)
            setInt(R.id.notifProgress, "setMax", 1000)
            setInt(R.id.notifProgress, "setProgress",
                if (dur > 0) ((posCapped * 1000) / dur).toInt().coerceIn(0, 1000) else 0)
            setImageViewResource(R.id.notifPlay,
                if (p.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
            if (art != null) setImageViewBitmap(R.id.notifArt, art)
            setOnClickPendingIntent(R.id.notifRewind, pi(AudioPlayerService.ACTION_REWIND, 31))
            setOnClickPendingIntent(R.id.notifPrev, pi(AudioPlayerService.ACTION_PREV, 32))
            setOnClickPendingIntent(R.id.notifPlay, pi(AudioPlayerService.ACTION_TOGGLE, 33))
            setOnClickPendingIntent(R.id.notifNext, pi(AudioPlayerService.ACTION_NEXT, 34))
            setOnClickPendingIntent(R.id.notifForward, pi(AudioPlayerService.ACTION_FASTFORWARD, 35))
        }

        val style = MediaNotificationCompat.MediaStyle().setShowActionsInCompactView(1, 2, 3)
        runCatching { session?.let { style.setMediaSession(it.sessionCompatToken) } }
            .onFailure { Log.w(TAG, "session token unavailable: ${it.message}") }

        val b = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_audio)
            .setContentTitle(title)
            .setContentText(timeText)
            .setSubText(if (p.isPlaying) "播放中 · " + timeText else "已暂停 · " + timeText)
            .setStyle(style)
            .setProgress(if (dur > 0) dur.toInt() else 0, posCapped.toInt(), false)
            // 时基：when = 此刻减去已播位置，再开系统计时器，显示就能自行往前走
            .setShowWhen(true)
            .setWhen(System.currentTimeMillis() - posCapped)
            .setUsesChronometer(true)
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
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
        // 不设 largeIcon 时，系统卡片左侧只能回落成默认图标
        if (art != null) b.setLargeIcon(art)
        return b.build()
    }

    /** 拿不到封面时，用与桌面一致的应用图标 */
    private fun appIconBitmap(): Bitmap? {
        iconCache?.let { return it }
        return runCatching {
            val d = ctx.packageManager.getApplicationIcon(ctx.packageName)
            val sz = 192
            val bmp = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            d.setBounds(0, 0, sz, sz)
            d.draw(c)
            bmp
        }.getOrNull()?.also { iconCache = it }
    }

    private fun artwork(meta: MediaMetadata?, key: String): Bitmap? {
        meta?.artworkData?.takeIf { it.isNotEmpty() }?.let {
            BitmapFactory.decodeByteArray(it, 0, it.size)?.let { b -> return b }
        }
        artCache.get(key)?.let { return it }
        val bmp = runCatching {
            listOf(AudioLibrary.BILI, AudioLibrary.DOUYIN, AudioLibrary.YOUTUBE, AudioLibrary.EXTRACT)
                .asSequence()
                .map { CoverStore.fileFor(ctx, CoverStore.keyFor(it, key)) }
                .firstOrNull { it.exists() && it.length() > 0 }
                ?.let { BitmapFactory.decodeFile(it.path) }
        }.getOrNull()
        if (bmp != null) {
            artCache.put(key, bmp)
            return bmp
        }
        return null
    }

    private fun placeholderBitmap(): Bitmap? {
        placeholder?.let { return it }
        return runCatching {
            val sz = 192
            val b = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888)
            val c = Canvas(b)
            val pt = Paint(Paint.ANTI_ALIAS_FLAG)
            pt.shader = LinearGradient(0f, 0f, sz.toFloat(), sz.toFloat(),
                intArrayOf(0xFF2B53C9.toInt(), 0xFF0E8F86.toInt()), null, Shader.TileMode.CLAMP)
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
