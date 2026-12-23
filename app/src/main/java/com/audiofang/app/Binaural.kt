package com.audiofang.app

/**
 * 空间感强度的交接点。
 *
 * 处理器实例由播放器线程持有、设置页在主线程调强度，用一个 volatile 变量交接，
 * 比让设置页直接持有 ExoPlayer 更干净，也不会让服务与设置页互相依赖。
 */
object Binaural {
    /** 0..1000，0 表示完全旁通（按字节透传，不参与处理） */
    @Volatile
    var level: Int = 0

    val processor by lazy { BinauralAudioProcessor() }
}
