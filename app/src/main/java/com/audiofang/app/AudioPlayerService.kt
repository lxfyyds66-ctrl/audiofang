package com.audiofang.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

/**
 * 后台播放服务。
 *
 * 选 MediaSessionService 而不是自己包 MediaPlayer，是为了把音频焦点、becomingNoisy、
 * 锁屏与蓝牙的 MediaSession 控制交给框架。但通知栏这张卡片 v1.5.6 起改为自己画
 * （见 [AudioNotifier]）：实测 Media3 默认通知在 OriginOS 上既不显示封面也没有进度线，
 * 而 media3-session 整个 jar 里没有任何 ProgressStyle/setProgress/ProgressBar 引用，
 * 说明默认实现压根没画。这里保留 MediaSession（锁屏与系统媒体控制照旧走会话），
 * 只把通知的呈现换成自定义 RemoteViews，并每秒推一次进度。
 */
class AudioPlayerService : MediaSessionService() {
    private var session: MediaSession? = null
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var notifier: AudioNotifier

    private val ticker = object : Runnable {
        override fun run() {
            val s = session ?: return
            onUpdateNotification(s)
            if (s.player.isPlaying) handler.postDelayed(this, 1000)
        }
    }

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            handler.removeCallbacks(ticker)
            if (isPlaying) handler.post(ticker) else session?.let { onUpdateNotification(it) }
        }

        override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
            session?.let { onUpdateNotification(it) }
        }

        override fun onEvents(player: Player, events: Player.Events) {
            if (events.containsAny(
                    Player.EVENT_POSITION_DISCONTINUITY,
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_IS_PLAYING_CHANGED
                )
            ) {
                session?.let { onUpdateNotification(it) }
            }
        }
    }

    /** 通知上三个按钮走应用内广播，不依赖厂商系统对媒体动作的实现。 */
    private val commands = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val p = session?.player ?: return
            when (intent?.action) {
                AudioNotifier.ACTION_PREV -> p.seekToPrevious()
                AudioNotifier.ACTION_NEXT -> p.seekToNext()
                AudioNotifier.ACTION_TOGGLE -> if (p.isPlaying) p.pause() else p.play()
                AudioNotifier.ACTION_SEEK -> {
                    // RemoteViews 派发不了拖动事件，只能按分区点按定位
                    val zone = intent.getIntExtra(AudioNotifier.EXTRA_ZONE, -1)
                    val dur = p.duration
                    if (zone in 0 until AudioNotifier.ZONES && dur > 0) {
                        val target = (dur * (zone + 0.5f) / AudioNotifier.ZONES).toLong()
                        runCatching { p.seekTo(target.coerceIn(0L, dur - 1)) }
                        handler.removeCallbacks(ticker)
                        handler.post(ticker)
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val player = ExoPlayer.Builder(this)
            .setAudioAttributes(AudioAttributes.DEFAULT, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
        // 封面：SimpleBitmapLoader 只走 HTTP，读不到存在 cacheDir 的本地封面，换成自己的加载器
        session = MediaSession.Builder(this, player)
            .setBitmapLoader(CoverBitmapLoader(applicationContext))
            .build()
        AudioFx.attach(player.audioSessionId)
        player.addListener(listener)

        notifier = AudioNotifier(applicationContext) { session?.let { onUpdateNotification(it) } }
        setMediaNotificationProvider(notifier)

        val filter = IntentFilter().apply {
            addAction(AudioNotifier.ACTION_PREV)
            addAction(AudioNotifier.ACTION_TOGGLE)
            addAction(AudioNotifier.ACTION_NEXT)
            addAction(AudioNotifier.ACTION_SEEK)
        }
        ContextCompat.registerReceiver(this, commands, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    /** 界面划走时，如果没在播就顺手停掉，避免空转的服务占内存。 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = session?.player
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0) {
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        runCatching { unregisterReceiver(commands) }
        session?.player?.removeListener(listener)
        session?.release()
        session = null
        AudioFx.release()
        super.onDestroy()
    }
}
