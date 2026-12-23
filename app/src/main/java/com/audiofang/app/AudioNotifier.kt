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
        return MediaNotification(NOTIFICATION_ID, build(session.player))
    }

    /** 由服务 ticker 每秒调用：绕开「状态没变化就不重建通知」的行为。 */
    @SuppressLint("MissingPermission")  // 清单已声明 POST_NOTIFICATIONS
    fun push() {
        val s = session ?: return
        runCatching {
            NotificationManagerCompat.from(ctx).notify(NOTIFICATION_ID, build(s.player))
        }.onFailure { Log.w(TAG, "push failed: ${it.message}") }
    }

    private fun build(p: Player): Notification {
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

        // 自绘区只留时间与 ±15 秒文字按钮：把 ProgressBar 画在 RemoteViews 里时，
        // 部分 ROM 重投通知也不刷新它，看起来就是死的；进度改由平台字段交给系统渲染
        val views = RemoteViews(ctx.packageName, R.layout.notif_audio).apply {
            setTextViewText(R.id.notifTime, timeText)
            setOnClickPendingIntent(R.id.notifRewind, pi(AudioPlayerService.ACTION_REWIND, 31))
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
