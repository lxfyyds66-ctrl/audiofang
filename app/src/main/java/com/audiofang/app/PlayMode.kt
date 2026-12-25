package com.audiofang.app

import androidx.media3.common.Player
import java.util.Locale

/**
 * 播放顺序的唯一换算来源。
 *
 * 刻意不自己定义 0/1/2：media3 的真实值是 REPEAT_MODE_OFF=0、REPEAT_MODE_ONE=1、
 * REPEAT_MODE_ALL=2（javap -constants 在 1.4.1 上核实）。注意 ONE 和 ALL 的顺序
 * 与直觉相反，自己编号会写成「界面显示列表循环、实际单曲循环」。
 *
 * 另一个关键点：随机播放在 media3 里不是 repeatMode 的一个取值，而是独立的布尔维度
 * `setShuffleModeEnabled(boolean)`（EVENT_SHUFFLE_MODE_ENABLED_CHANGED=9、
 * COMMAND_SET_SHUFFLE_MODE=14，同样已核实）。ExoPlayer.Builder 也没有
 * setShuffleModeEnabled，只能在 player 实例上设置。所以这里把「界面上的四态顺序」
 * 显式映射成 (repeatMode, shuffle) 二元组，并提供反推函数 orderOf()——
 * 因为线控或系统卡片可能单独改动其中一个维度，界面必须能从播放器当前真实状态反推标签，
 * 不能显示一个自己记的、与播放器不符的值。
 */
object PlayMode {
    const val ORDER_SEQ = 0
    const val ORDER_LOOP = 1
    const val ORDER_ONE = 2
    const val ORDER_SHUFFLE = 3

    /** 点一下按 顺序播放 → 列表循环 → 单曲循环 → 随机播放 → 顺序播放 轮转 */
    val ORDERS = intArrayOf(ORDER_SEQ, ORDER_LOOP, ORDER_ONE, ORDER_SHUFFLE)

    // 四个分支全部显式写出，不用 else 兜底：这样"每个顺序对应哪两个维度"是可被静态核验的，
    // 而不是靠阅读者推断 fallthrough 的语义
    fun repeatOf(order: Int): Int = when (order) {
        ORDER_SEQ -> Player.REPEAT_MODE_OFF
        ORDER_LOOP -> Player.REPEAT_MODE_ALL
        ORDER_ONE -> Player.REPEAT_MODE_ONE
        ORDER_SHUFFLE -> Player.REPEAT_MODE_ALL
        else -> Player.REPEAT_MODE_ALL
    }

    /**
     * 随机播放必须同时带列表循环：只开 shuffle 而 repeat=OFF 的话，随机到最后一首就停，
     * 用户会以为"随机坏了"。单曲循环时 shuffle 必须关闭，否则语义直接冲突。
     */
    fun shuffleOf(order: Int): Boolean = when (order) {
        ORDER_SEQ -> false
        ORDER_LOOP -> false
        ORDER_ONE -> false
        ORDER_SHUFFLE -> true
        else -> false
    }

    /** 从播放器真实状态反推界面顺序；repeat 三个取值都要覆盖 */
    fun orderOf(repeat: Int, shuffle: Boolean): Int = when {
        shuffle -> ORDER_SHUFFLE
        repeat == Player.REPEAT_MODE_ONE -> ORDER_ONE
        repeat == Player.REPEAT_MODE_OFF -> ORDER_SEQ
        repeat == Player.REPEAT_MODE_ALL -> ORDER_LOOP
        else -> ORDER_LOOP
    }

    fun label(order: Int): String = when (order) {
        ORDER_SEQ -> "顺序播放"
        ORDER_LOOP -> "列表循环"
        ORDER_ONE -> "单曲循环"
        ORDER_SHUFFLE -> "随机播放"
        else -> "列表循环"
    }

    /** 通知卡片那一行很窄，用短词 */
    fun short(order: Int): String = when (order) {
        ORDER_SEQ -> "顺序"
        ORDER_LOOP -> "循环"
        ORDER_ONE -> "单曲"
        ORDER_SHUFFLE -> "随机"
        else -> "循环"
    }

    fun nextOrder(order: Int): Int {
        val i = ORDERS.indexOf(order)
        return if (i < 0) ORDER_LOOP else ORDERS[(i + 1) % ORDERS.size]
    }

    /** 首次使用的默认：列表循环（本地音乐播放器的直觉行为） */
    fun default(): Int = ORDER_LOOP
}

/**
 * 定时关闭。
 *
 * 只记两件事：一个绝对结束时间点，以及「播完当前」开关。不自建线程——倒计时检查
 * 挂在播放服务已有的刷新循环上，服务一停自然消失，不留孤儿计时器。
 * 到点行为是「暂停」而不是「停止并释放」：典型场景是听着入睡，醒来还能接着听。
 *
 * 除了固定档位，还支持自定义分钟：输入值一律夹进 [MIN_MINUTES, MAX_MINUTES]。
 * 这层限幅是必须的——传 0 或负数会算出一个已经过去的时间点，导致"设了定时立刻暂停"；
 * 传一个极大值则等于永不停止，用户以为功能坏了。
 */
object SleepTimer {
    const val AFTER_TRACK = -1

    /** 自定义分钟合法区间：1 分钟起、5 小时封顶 */
    const val MIN_MINUTES = 1
    const val MAX_MINUTES = 300

    /** 通知卡片「点一下轮转」的档位序列 */
    val CYCLE = intArrayOf(0, 15, 30, 45, 60, 90, AFTER_TRACK)
    val CHOICES = intArrayOf(0, 15, 30, 45, 60, 90)

    @Volatile
    var endAt: Long = 0L
        private set

    @Volatile
    var afterTrack: Boolean = false
        private set

    @Volatile
    var setMinutes: Int = 0
        private set

    /** >0 表示当前是用户自定义的分钟数（不在固定档位里） */
    @Volatile
    var customMinutes: Int = 0
        private set

    fun start(minutes: Int) {
        if (minutes == AFTER_TRACK) {
            afterTrack = true
            endAt = 0L
            setMinutes = AFTER_TRACK
            customMinutes = 0
        } else if (minutes <= 0) {
            afterTrack = false
            endAt = 0L
            setMinutes = 0
            customMinutes = 0
        } else {
            val m = minutes.coerceIn(MIN_MINUTES, MAX_MINUTES)
            afterTrack = false
            setMinutes = m
            customMinutes = if (CHOICES.contains(m)) 0 else m
            endAt = System.currentTimeMillis() + m * 60_000L
        }
        Prefs.sleepMinutes = setMinutes
    }

    /** 自定义分钟：越界夹取，<=0 视为关闭；返回真正生效的分钟数 */
    fun setCustom(minutes: Int): Int {
        if (minutes <= 0) {
            cancel()
            return 0
        }
        val m = minutes.coerceIn(MIN_MINUTES, MAX_MINUTES)
        start(m)
        return m
    }

    /** 服务重建时接回设定；绝对时间点不恢复，否则很久之后重启会立刻误暂停 */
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

    /**
     * 通知卡片轮转：关→15→30→45→60→90→播完当前→关。
     * 当前若是自定义分钟（不在档位里），第一下先关掉，避免用户看到数值莫名跳到档位值。
     */
    fun cycle(): Int {
        val cur = if (afterTrack) AFTER_TRACK else setMinutes
        val i = CYCLE.indexOf(cur)
        val nxt = if (i < 0) 0 else CYCLE[(i + 1) % CYCLE.size]
        start(nxt)
        return nxt
    }

    fun choiceLabels(): List<String> = listOf(
        "不开启", "播完当前", "15 分钟", "30 分钟", "45 分钟", "60 分钟", "90 分钟",
        "自定义（1~" + MAX_MINUTES + " 分钟）"
    )

    /** -2 表示「自定义」入口，由界面弹输入框处理 */
    fun choiceValues(): List<Int> = listOf(0, AFTER_TRACK, 15, 30, 45, 60, 90, -2)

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
        customMinutes > 0 -> "定时 " + mmss() + "（自定义 " + customMinutes + "分）"
        else -> "定时 " + mmss()
    }
}
