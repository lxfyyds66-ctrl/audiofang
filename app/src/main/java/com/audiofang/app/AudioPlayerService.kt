package com.audiofang.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.util.ArrayList
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector

/**
 * 后台播放服务。
 *
 * v1.5.9 把通知栏改回交给 Media3 默认 provider，原因是 v1.5.7/1.5.8 的自绘路线方向错了：
 * 别的音乐应用能在通知里拖动进度，靠的是系统媒体卡片 —— 那条滑条由 SystemUI 根据
 * MediaSession 上报的 PlaybackState 绘制，应用自绘的 RemoteViews 反而会被 ROM 忽略
 * （用户截图里 v1.5.8 只剩一组按钮、进度条死在 0:00，就是自绘层被丢弃、
 * 而会话位置又没周期上报的结果）。
 *
 * 因此本版做三件事：
 * 1) setPeriodicPositionUpdateEnabled(true)：让系统卡片拿到周期位置，进度才会走、才会可拖；
 * 2) 封面以内联 artworkData 传（见 PlayerPage），不依赖 URI 跨进程权限；
 * 3) ±15 秒通过 setCustomLayout 的自定义 SessionCommand 注入系统卡片，
 *    命令回调挂在 MediaSession.Callback 上（MediaSessionService 本身没有 onCustomCommand）。
 *
 * v1.6.7 曾把音频链回到默认渲染器：当时移除了空间感可调项，原先为它挂的自定义
 * AudioProcessor 属于每帧白跑，整条删掉后顺带恢复了 offload 省电路径。
 *
 * v1.8.1 又改回自定义渲染工厂，但原因不同且必须写清：交叉馈送是采样级立体声矩阵，
 * 系统效果器（DynamicsProcessing）没有这个能力，而 media3 1.4.1 的 ExoPlayer.Builder
 * 也没有 setAudioProcessors，唯一的注入点是重写 buildAudioRenderers。
 * 代价如实记录：挂自定义 AudioProcessor 后播放器放弃 offload 路径，后台播放功耗略增；
 * 与 v1.6.7 删掉的那条链的区别是——那个处理器强度恒为 0（白跑），这个真在加工样本，
 * 且强度为 0 时逐字节透传、不改变信号。均衡器仍走 DynamicsProcessing，挂在 audioSession 上，
 * 与本渲染链彼此独立。
 */
class AudioPlayerService : MediaSessionService() {
    private var session: MediaSession? = null
    /** audioSessionId 只在 ExoPlayer 上有，MediaSession.getPlayer() 返回的是 Player */
    private var exo: ExoPlayer? = null
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var notifier: AudioNotifier

    /**
     * 通知刷新循环。
     *
     * v1.6.3 只在 onIsPlayingChanged 里 post 一次，且循环靠 isPlaying 续期；
     * 用户截图显示时间停在 0:00、进度无填充，说明这个循环没能持续跑起来
     * （事件顺序或暂停态起步都会让它断掉）。
     * 现在改成服务存活期间**无条件自续**的循环：每 1000ms 推一次，
     * 未播放时降到 3000ms 省资源。是否真的推出去，由 AudioNotifier 的序号在通知上可见。
     */
    private val ticker = object : Runnable {
        override fun run() {
            val sess = session
            runCatching {
                if (sess != null) {
                    onUpdateNotification(sess)
                    if (::notifier.isInitialized) notifier.push()
                }
            }
            // 排期必须在本轮成败判定之外。v1.6.4 把 postDelayed 写在 try 分支里，
            // onUpdateNotification 一抛异常就再也不排期 —— 用户两张相隔 7 分钟的截图里
            // 刷新序号都停在 #5，就是这个原因。
            // 定时到点：暂停而不是停止释放，醒来还能接着听
            if (SleepTimer.expired()) {
                runCatching { sess?.player?.pause() }
                SleepTimer.cancel()
            }
            val playing = runCatching { sess?.player?.isPlaying == true }.getOrDefault(true)
            // 定时生效期间固定一秒一轮，否则通知上的倒计时秒数会显示不准
            handler.postDelayed(this,
                if (playing || SleepTimer.active()) 1000L else 3000L)
        }
    }

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            // 立刻刷一次按钮态与进度，循环本身由 onCreate 启动并自续
            session?.let { onUpdateNotification(it) }
            if (::notifier.isInitialized) notifier.push()
        }

        override fun onPlaybackStateChanged(state: Int) {
            // 首次 onCreate 时 AudioTrack 可能还没建，此时 audioSessionId 为 0，
            // 挂错会话就是"效果器建了但完全没作用"，所以这里补挂（attach 幂等）
            exo?.let { AudioFx.attach(it.audioSessionId) }
        }

        override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
            // 「播完当前就停」只在这里生效：能换曲说明上一条已经播完
            if (SleepTimer.afterTrack) {
                runCatching { session?.player?.pause() }
                SleepTimer.cancel()
            }
            session?.let { onUpdateNotification(it) }
            if (::notifier.isInitialized) notifier.push()
        }

        /**
         * 顺序的单一写入点：播放器是真相来源，界面和通知都从它读。
         * 不管改动来自 app 按钮、通知按钮还是系统卡片，落盘与刷新都走这里。
         */
        /**
         * shuffle 与 repeat 是两个独立维度，任一路径改动都要落盘并刷新通知；
         * 顺序值由当前真实状态反推，界面与通知才不会显示过期标签。
         */
        override fun onShuffleModeEnabledChanged(enabled: Boolean) {
            val p = session?.player ?: return
            Prefs.playOrder = PlayMode.orderOf(p.repeatMode, enabled)
            if (::notifier.isInitialized) notifier.push()
        }

        override fun onRepeatModeChanged(mode: Int) {
            Prefs.repeatMode = mode
            // 同步单一真相：否则 playOrder 会停在旧值，下次进服务又把 shuffle 覆盖回去
            Prefs.playOrder = PlayMode.orderOf(mode, session?.player?.shuffleModeEnabled == true)
            session?.let { onUpdateNotification(it) }
            if (::notifier.isInitialized) notifier.push()
        }
    }

    /** 自绘时代遗留的应用内广播按钮，仍保留以兼容通知上的旧点击区。 */
    private val commands = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val p = session?.player ?: return
            when (intent?.action) {
                ACTION_PREV -> prevTrack(p)
                ACTION_NEXT -> p.seekToNext()
                ACTION_SEEK -> seekToPercent(p, intent.getIntExtra(AudioNotifier.EXTRA_PERCENT, -1))
                ACTION_TOGGLE -> if (p.isPlaying) p.pause() else p.play()
                ACTION_REWIND -> seekBy(p, -15_000L)
                ACTION_FASTFORWARD -> seekBy(p, 15_000L)
                ACTION_MODE -> {
                    val nx = PlayMode.nextOrder(
                        PlayMode.orderOf(p.repeatMode, p.shuffleModeEnabled)
                    )
                    applyOrder(p, nx)
                }
                ACTION_SLEEP -> {
                    SleepTimer.cycle()
                    if (::notifier.isInitialized) notifier.push()
                }
                ACTION_SLEEP_SET -> {
                    SleepTimer.start(intent?.getIntExtra(EXTRA_SLEEP, 0) ?: 0)
                    if (::notifier.isInitialized) notifier.push()
                }
            }
        }
    }

    /**
     * 上一曲。
     *
     * 不能用 Player.seekToPrevious()：ExoPlayer 的语义是"当前位置超过回跳阈值时
     * 先回到本条开头"，所以用户听到的是重播当前音频而不是切上一首。
     * 这里按索引显式跳转；已在第一首时才回到本条开头。
     */
    /**
     * 把顺序值展开成播放器的两个维度。
     * 必须同时设 repeat 和 shuffle：只设 repeatMode 的话随机播放永远不会开。
     */
    private fun applyOrder(p: androidx.media3.common.Player, order: Int, persist: Boolean = true) {
        runCatching {
            p.shuffleModeEnabled = PlayMode.shuffleOf(order)
            p.repeatMode = PlayMode.repeatOf(order)
        }
        if (persist) {
            Prefs.playOrder = order
            Prefs.repeatMode = PlayMode.repeatOf(order)
        }
    }

    private fun prevTrack(p: Player) {
        val idx = p.currentMediaItemIndex
        runCatching { if (idx > 0) p.seekTo(idx - 1, 0L) else p.seekTo(0L) }
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    /** 通知进度条分区点按：percent 是 0..99 的整数段号映射，RemoteViews 派发不了拖动 */
    private fun seekToPercent(p: Player, percent: Int) {
        if (percent < 0) return
        val dur = p.duration
        if (dur <= 0) return
        val target = (dur * percent) / 100
        runCatching { p.seekTo(target.coerceIn(0L, dur - 1)) }
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    private fun seekBy(p: Player, deltaMs: Long) {
        val dur = p.duration
        val target = (p.currentPosition + deltaMs).coerceAtLeast(0L)
        runCatching { p.seekTo(if (dur > 0) minOf(target, dur - 1) else target) }
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    /**
     * 系统卡片上的按钮顺序：后退15 / 上一曲 / 播放暂停 / 下一曲 / 前进15。
     * ±15 秒 Player 没有对应标准命令，必须是自定义 SessionCommand。
     */
    private fun buildButtons(): List<CommandButton> = listOf(
        CommandButton.Builder()
            .setDisplayName("后退 15 秒")
            .setIconResId(R.drawable.ic_rewind15)
            .setSessionCommand(SessionCommand(ACTION_REWIND, Bundle()))
            .build(),
        // 刻意不用 COMMAND_SEEK_TO_PREVIOUS：那个命令在当前位置靠后时会先回到本条开头
        CommandButton.Builder()
            .setDisplayName("上一曲")
            .setIconResId(R.drawable.ic_skip_previous)
            .setSessionCommand(SessionCommand(ACTION_PREV, Bundle()))
            .build(),
        CommandButton.Builder()
            .setPlayerCommand(Player.COMMAND_PLAY_PAUSE)
            .setDisplayName("播放或暂停")
            .build(),
        CommandButton.Builder()
            .setPlayerCommand(Player.COMMAND_SEEK_TO_NEXT)
            .setDisplayName("下一曲")
            .build(),
        CommandButton.Builder()
            .setDisplayName("前进 15 秒")
            .setIconResId(R.drawable.ic_forward15)
            .setSessionCommand(SessionCommand(ACTION_FASTFORWARD, Bundle()))
            .build()
    )

    private val callback = object : MediaSession.Callback {
        override fun onCustomCommand(
            session: MediaSession,
            controllerInfo: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult> {
            val pl = session.player
            when (customCommand.customAction) {
                ACTION_REWIND -> seekBy(pl, -15_000L)
                ACTION_FASTFORWARD -> seekBy(pl, 15_000L)
                ACTION_PREV -> prevTrack(pl)
                ACTION_MODE -> {
                    val nx = PlayMode.nextOrder(
                        PlayMode.orderOf(pl.repeatMode, pl.shuffleModeEnabled)
                    )
                    applyOrder(pl, nx)
                }
                ACTION_SLEEP -> SleepTimer.cycle()
                ACTION_SLEEP_SET -> SleepTimer.start(args.getInt(EXTRA_SLEEP, 0))
                else -> return Futures.immediateFuture(
                    SessionResult(SessionResult.RESULT_ERROR_NOT_SUPPORTED)
                )
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }
    }

    override fun onCreate() {
        super.onCreate()
        val player = ExoPlayer.Builder(this)
            // 交叉馈送是采样级立体声矩阵，系统效果器没有这个能力，只能挂在 Media3 渲染链上。
            // 不重写 buildAudioRenderers 就没法注入 AudioProcessor（1.4.1 的
            // ExoPlayer.Builder 没有 setAudioProcessors，DefaultRenderersFactory 也没有）。
            // 代价如实说明：加了自定义处理器，播放器会放弃 offload 路径，功耗略升。
            .setRenderersFactory(object : DefaultRenderersFactory(this) {
                override fun buildAudioRenderers(
                    context: Context,
                    extensionRendererMode: Int,
                    mediaCodecSelector: MediaCodecSelector,
                    enableDecoderFallback: Boolean,
                    audioSink: AudioSink,
                    handler: Handler,
                    eventListener: AudioRendererEventListener,
                    renderers: ArrayList<Renderer>
                ) {
                    renderers.add(
                        MediaCodecAudioRenderer(
                            context, mediaCodecSelector, handler, eventListener,
                            AudioCapabilities.getCapabilities(context),
                            Crossfeed.processor
                        )
                    )
                }
            })
            .setAudioAttributes(AudioAttributes.DEFAULT, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
        // 播放顺序与定时是持久偏好，服务重建后要接回来，
        // 否则「杀掉重进就变回默认」会被当成设置没保存
        // 旧版本只存了 repeatMode，这里把它迁移成 playOrder；迁移后仍以 playOrder 为单一真相
        val stored = if (Prefs.playOrder >= 0) Prefs.playOrder
                     else PlayMode.orderOf(Prefs.repeatMode, false)
        Prefs.playOrder = stored
        runCatching { applyOrder(player, stored, persist = false) }
        SleepTimer.restore()
        exo = player
        session = MediaSession.Builder(this, player)
            .setBitmapLoader(CoverBitmapLoader(applicationContext))
            .setCallback(callback)
            .setPeriodicPositionUpdateEnabled(true)
            .setCustomLayout(buildButtons())
            .build()
        // ExoPlayer 的 audioSessionId 要等 AudioTrack 建好才有效，首次可能是 0，
        // 挂错会话就是"效果器建了但完全没作用"，所以状态变化时再补挂一次（attach 幂等）
        Crossfeed.applyFromPrefs()
        AudioFx.attach(player.audioSessionId)
        player.addListener(listener)
        // 自绘通知层：OriginOS 只在这层存在时才画出进度线与自定义按钮，
        // 交回 Media3 默认 provider 会退化成三个标准按钮的最简卡片（v1.5.9 实测）。
        notifier = AudioNotifier(applicationContext)
        setMediaNotificationProvider(notifier)

        val filter = IntentFilter().apply {
            addAction(ACTION_PREV)
            addAction(ACTION_TOGGLE)
            addAction(ACTION_NEXT)
            addAction(ACTION_REWIND)
            addAction(ACTION_FASTFORWARD)
            addAction(ACTION_SEEK)
            addAction(ACTION_MODE)
            addAction(ACTION_SLEEP)
            addAction(ACTION_SLEEP_SET)
        }
        ContextCompat.registerReceiver(this, commands, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        // 循环不依赖播放事件启动，避免"通知停在首次快照"
        handler.post(ticker)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    /** 界面划走时，没在播就顺手停掉，避免空转的服务占内存。 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = session?.player
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0) {
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        exo = null
        runCatching { unregisterReceiver(commands) }
        session?.player?.removeListener(listener)
        session?.release()
        session = null
        AudioFx.release()
        super.onDestroy()
    }

    companion object {
        const val ACTION_PREV = "com.audiofang.app.action.PREV"
        const val ACTION_TOGGLE = "com.audiofang.app.action.TOGGLE"
        const val ACTION_NEXT = "com.audiofang.app.action.NEXT"
        const val ACTION_REWIND = "com.audiofang.app.action.REWIND15"
        const val ACTION_FASTFORWARD = "com.audiofang.app.action.FFWD15"
        const val ACTION_SEEK = "com.audiofang.app.action.SEEK_PERCENT"
        const val ACTION_MODE = "com.audiofang.app.action.MODE"
        const val ACTION_SLEEP = "com.audiofang.app.action.SLEEP"
        const val ACTION_SLEEP_SET = "com.audiofang.app.action.SLEEP_SET"
        const val EXTRA_SLEEP = "sleepMinutes"
    }
}








