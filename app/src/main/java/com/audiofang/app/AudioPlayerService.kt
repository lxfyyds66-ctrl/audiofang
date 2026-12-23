package com.audiofang.app

import android.content.Intent
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.common.AudioAttributes
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

/**
 * 后台播放服务。
 *
 * 选 Media3 的 MediaSessionService 而不是自己包 MediaPlayer，是为了把最容易出兼容问题的
 * 三件事交给框架：前台通知（含播放/暂停/上下曲与进度条）、锁屏与蓝牙的 MediaSession 控制、
 * 以及音频焦点与becomingNoisy。自己写这套在 Android 10~14 各 ROM 上翻车概率很高。
 *
 * 通知由 Media3 的 MediaNotificationManager 自动发出并负责 startForeground，
 * 所以这里不需要手写通知代码；清单里必须声明 foregroundServiceType="mediaPlayback"
 * 并加 FOREGROUND_SERVICE_MEDIA_PLAYBACK 权限，否则 Android 14 上起服务直接崩。
 */
class AudioPlayerService : MediaSessionService() {
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        val player = ExoPlayer.Builder(this)
            .setAudioAttributes(AudioAttributes.DEFAULT, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
        // 封面：SimpleBitmapLoader 只走 HTTP，读不到我们存在 cacheDir 的本地封面，
        // 所以换成自己的加载器（file:// 本地解码，其余走网络）。
        session = MediaSession.Builder(this, player)
            .setBitmapLoader(CoverBitmapLoader(applicationContext))
            .build()
        // 音效必须挂在同一个 audioSessionId 上，否则改了没声音变化
        AudioFx.attach(player.audioSessionId)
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
        session?.run { release() }
        session = null
        super.onDestroy()
    }
}
