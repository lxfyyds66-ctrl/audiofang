package com.audiofang.app

import androidx.media3.common.Player
import java.util.Locale

/**
 * 播放顺序的唯一换算来源。
 *
 * 刻意不自己定义 0/1/2：media3 的真实值是 REPEAT_MODE_OFF=0、REPEAT_MODE_ONE=1、
 * REPEAT_MODE_ALL=2（javap -constants 在 1.4.1 上核实）。注意 ONE 和 ALL 的顺序
 * 与"顺序→列表循环→单曲循环"的直觉相反——上一版我自己编号成 ALL=1/ONE=2，
 * 真跑起来会变成「界面写着列表循环、实际单曲循环」。所以这里一律直接引用 Player 常量，
 * 让编译器替我对齐，不留任何凭记忆的数值假设。
 *
 * app 播放页与通知卡片都只做「显示 + 触发切换」，落盘集中在服务的
 * onRepeatModeChanged（唯一写入点），避免两处各自维护状态导致不一致。
 */
object PlayMode {
    /** 点一下按 顺序播放 → 列表循环 → 单曲循环 轮转 */
    val STEPS = intArrayOf(Player.REPEAT_MODE_OFF, Player.REPEAT_MODE_ALL, Player.REPEAT_MODE_ONE)

    fun label(mode: Int): String = when (mode) {
        Player.REPEAT_MODE_OFF -> "顺序播放"
        Player.REPEAT_MODE_ALL -> "列表循环"
        Player.REPEAT_MODE_ONE -> "单曲循环"
        else -> "列表循环"
    }

    /** 通知卡片那一行很窄，用短词 */
    fun short(mode: Int): String = when (mode) {
        Player.REPEAT_MODE_OFF -> "顺序"
        Player.REPEAT_MODE_ALL -> "循环"
        Player.REPEAT_MODE_ONE -> "单曲"
        else -> "循环"
    }

    fun next(mode: Int): Int {
        val i = STEPS.indexOf(mode)
        return if (i < 0) Player.REPEAT_MODE_ALL else STEPS[(i + 1) % STEPS.size]
    }

    /** 首次使用时的默认：列表循环（本地音乐播放器的直觉行为） */
    fun default(): Int = Player.REPEAT_MODE_ALL
}

/**
 * 定时关闭。
 *
 * 只记两件事：一个绝对结束时间点，以及「播完当前就停」这个开关。
 * 不自建线程——倒计时由播放服务的刷新循环检查，服务一停自然消失，不留孤儿计时器；
 * 而 app 界面退出后服务仍在播放，定时也必须继续有效，所以状态放在进程内单例，
 * 界面与服务读写的都是同一个对象。
 *
 * 到点行为是「暂停」而不是「停止并释放」：用户多半是想听着入睡，醒来还能接着听。
 */
object SleepTimer {
    /** 通知卡片「点一下轮转」的档位，0 表示关闭 */
    val CHOICES = intArrayOf(0, 15, 30, 45, 60, 90)
    const val AFTER_TRACK = -1

    @Volatile
    var endAt: Long = 0L
        private set

    @Volatile
    var afterTrack: Boolean = false
        private set

    @Volatile
    var setMinutes: Int = 0
        private set

    fun start(minutes: Int) {
        setMinutes = minutes
        if (minutes == AFTER_TRACK) {
            afterTrack = true
            endAt = 0L
        } else {
            afterTrack = false
            endAt = if (minutes > 0) System.currentTimeMillis() + minutes * 60_000L else 0L
        }
        Prefs.sleepMinutes = minutes
    }

    /**
     * 服务重建时接回设定。
     * 只恢复「播完当前」这种无期限开关；分钟倒计时不恢复绝对时间点，
     * 否则服务隔了很久重启会因为已过期而立刻误暂停。
     */
    fun restore() {
        if (Prefs.sleepMinutes == AFTER_TRACK) start(AFTER_TRACK)
    }

    fun cancel() {
        start(0)
    }

    fun active(): Boolean = afterTrack || endAt > 0L

    fun expired(): Boolean = endAt > 0L && System.currentTimeMillis() >= endAt

    fun remainingMs(): Long =
        if (endAt <= 0L) 0L else (endAt - System.currentTimeMillis()).coerceAtLeast(0L)

    /** 通知卡片上按档位轮转：关→15→30→45→60→90→关 */
    fun cycle(): Int {
        val cur = if (afterTrack) AFTER_TRACK else setMinutes
        val i = CHOICES.indexOf(cur)
        val nxt = if (i < 0) CHOICES[1] else CHOICES[(i + 1) % CHOICES.size]
        start(nxt)
        return nxt
    }

    /** 播放页给完整档位（含「播完当前」） */
    fun choiceLabels(): List<String> =
        listOf("不开启", "播完当前", "15 分钟", "30 分钟", "45 分钟", "60 分钟", "90 分钟")

    fun choiceValues(): List<Int> = listOf(0, AFTER_TRACK, 15, 30, 45, 60, 90)

    fun mmss(): String {
        val total = remainingMs() / 1000L
        val h = total / 3600L
        val m = (total % 3600L) / 60L
        val s = total % 60L
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    fun label(): String = when {
        afterTrack -> "定时：播完当前"
        setMinutes == 0 -> "定时：关"
        else -> "定时 " + mmss()
    }
}
