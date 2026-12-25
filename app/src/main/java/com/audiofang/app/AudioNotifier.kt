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
import android.graphics.Paint
import android.graphics.RectF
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
 * v1.6.6 按用户真机反馈修四点：
 *
 * 1) 状态栏/卡片行首图标是安卓机器人。v1.6.5 归因为 vector 带 tint 解析失败，
 *    v1.6.7 改用跨进程位图仍无效 —— OriginOS 会忽略 IconCompat 位图。
 *    v1.6.8 起只按密度提供位图资源 id（drawable-xxhdpi 等目录下的 ic_stat_audio.png），与桌面图标同图。
 *
 * 2) 卡片里应用名下面那一格要是原视频缩略图，拿不到时退回应用图标
 *    ——不再用自绘波形占位图，避免出现"第三个陌生的图标"。
 *
 * 3) 卡片上的"刷新 #N"按用户要求去掉（内部计数保留，仅不再渲染到界面）。
 *
 * 4) 进度条可点按定位：RemoteViews 不会把触摸拖动事件送进应用进程，
 *    这是平台限制，任何应用都做不到在通知里拖滑条。所以做成 12 个等宽透明点击区，
 *    点哪跳到哪；真正的拖拽仍用 App 内播放页。
 *
 * 另外修「上一曲」：Player.seekToPrevious() 在当前位置超过阈值时的语义是
 * "先回到本条开头"，用户要的是立刻切上一首，因此改为显式按索引跳转。
 */
class AudioNotifier(private val ctx: Context) : MediaNotification.Provider {

    companion object {
        const val CHANNEL_ID = "audiofang_playback"
        const val NOTIFICATION_ID = 0x5AF01

        /** 进度条点击分区数 */
        const val ZONES = 12
        const val EXTRA_PERCENT = "percent"

        private const val TAG = "AudioNotifier"
    }

    private var session: MediaSession? = null
    private val artCache = LruCache<String, Bitmap>(8)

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
        return MediaNotification(NOTIFICATION_ID, build(session.player))
    }

    /** 服务 ticker 每秒调用：只做 notify，startForeground 由 MediaSessionService 自己维护 */
    @SuppressLint("MissingPermission")  // 清单已声明 POST_NOTIFICATIONS
    fun push() {
        val s = session ?: return
        val n = runCatching { build(s.player) }.getOrNull() ?: return
        runCatching { NotificationManagerCompat.from(ctx).notify(NOTIFICATION_ID, n) }
            .onFailure { Log.w(TAG, "notify failed: ${it.message}") }
    }

    /**
     * 播放位置。player.currentPosition 在某些链路上会长时间回报同一值（含 0），
     * 直接用它通知就永远显示 0:00。回报有变化时以它为准，卡住时按墙钟推进。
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

        val cover = artwork(meta, title)
        val appIcon = AppIcon.bitmap(ctx)
        val big = cover ?: appIcon          // 应用名下面那一格：封面优先，否则用应用图标

        val views = RemoteViews(ctx.packageName, R.layout.notif_audio).apply {
            setTextViewText(R.id.notifTitle, title)
            // 用户要求隐藏"刷新 #N"，只留播放状态
            setTextViewText(R.id.notifState, if (p.isPlaying) "播放中" else "已暂停")
            setTextViewText(R.id.notifTime, timeText)
            setInt(R.id.notifProgress, "setMax", 1000)
            setInt(R.id.notifProgress, "setProgress",
                if (dur > 0) ((posCapped * 1000) / dur).toInt().coerceIn(0, 1000) else 0)
            setImageViewResource(R.id.notifPlay,
                if (p.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
            if (big != null) setImageViewBitmap(R.id.notifArt, big)
            setOnClickPendingIntent(R.id.notifRewind, pi(AudioPlayerService.ACTION_REWIND, 31))
            setOnClickPendingIntent(R.id.notifPrev, pi(AudioPlayerService.ACTION_PREV, 32))
            setOnClickPendingIntent(R.id.notifPlay, pi(AudioPlayerService.ACTION_TOGGLE, 33))
            setOnClickPendingIntent(R.id.notifNext, pi(AudioPlayerService.ACTION_NEXT, 34))
            setOnClickPendingIntent(R.id.notifForward, pi(AudioPlayerService.ACTION_FASTFORWARD, 35))
            // 只显示 repeatMode 会漏掉随机：从播放器两个维度反推顺序再取标签
            val order184 = PlayMode.orderOf(p.repeatMode, p.shuffleModeEnabled)
            setTextViewText(R.id.notifMode, "顺序：" + PlayMode.label(order184))
            setTextViewText(R.id.notifSleep, SleepTimer.label())
            setOnClickPendingIntent(R.id.notifMode, pi(AudioPlayerService.ACTION_MODE, 36))
            setOnClickPendingIntent(R.id.notifSleep, pi(AudioPlayerService.ACTION_SLEEP, 37))
            for (z in 0 until ZONES) {
                setOnClickPendingIntent(zoneId(z), zonePi(z))
            }
        }

        val style = MediaNotificationCompat.MediaStyle().setShowActionsInCompactView(1, 2, 3)
        runCatching { session?.let { style.setMediaSession(it.sessionCompatToken) } }
            .onFailure { Log.w(TAG, "session token unavailable: ${it.message}") }

        val b = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(timeText)
            .setSubText(if (p.isPlaying) "播放中" else "已暂停")
            .setStyle(style)
            .setProgress(if (dur > 0) dur.toInt() else 0, posCapped.toInt(), false)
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

        // 卡片首行只能用**位图资源 id**。两条更"讲究"的路都在真机上被证明无效：
        // v1.6.5 用带 android:tint 的 vector，system_server 解析失败；
        // v1.6.7 用 IconCompat.createWithBitmap(应用图标位图)，OriginOS 直接忽略跨进程位图。
        // 两次的表现都是回落到系统默认机器人 —— 用户 1.6.7 的截图证实。
        // 现在按密度给 drawable-xxhdpi 等目录下的 ic_stat_audio.png，与桌面图标同一套图形。
        // 小图标必须是「透明背景 + 纯白剪影」的 template 图标，这是 Android 的规范要求，
        // 也是同设备能正常显示图标的第三方应用的做法（其 ic.png：96x96、四角 alpha=0、
        // 不透明像素全白、覆盖约 37%）。此前六轮给的都是不透明的彩色圆角方块（覆盖约 95%），
        // 系统判定不合规范即弃用并回落默认图标 —— 这才是六轮全败的统一原因，
        // 与 vector/位图、drawable/mipmap 目录都无关。
        runCatching { b.setSmallIcon(R.drawable.ic_stat_audio) }
            .onFailure { Log.w(TAG, "small icon resource failed: ${it.message}") }
        // 首行那一格：另走 API 31+ 的头部图标通道（与上面那条蒙版路径互相独立）
        if (big != null) b.setLargeIcon(big)
        return b.build()
    }

    private fun zoneId(z: Int): Int = when (z) {
        0 -> R.id.notifZ0; 1 -> R.id.notifZ1; 2 -> R.id.notifZ2; 3 -> R.id.notifZ3
        4 -> R.id.notifZ4; 5 -> R.id.notifZ5; 6 -> R.id.notifZ6; 7 -> R.id.notifZ7
        8 -> R.id.notifZ8; 9 -> R.id.notifZ9; 10 -> R.id.notifZ10; else -> R.id.notifZ11
    }

    /** 点第 z 区跳到该段中点，对应整曲的百分比位置 */
    private fun zonePi(z: Int): PendingIntent {
        val i = Intent(AudioPlayerService.ACTION_SEEK).setPackage(ctx.packageName)
        i.putExtra(EXTRA_PERCENT, ((z * 100 / ZONES) + (50 / ZONES)))
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        return PendingIntent.getBroadcast(ctx, 60 + z, i, flags)
    }

    /** 从桌面图标渲染出与品牌一致的位图（用于 largeIcon 兜底） */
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
