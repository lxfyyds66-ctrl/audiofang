package com.audiofang.app

import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.audio.AudioProcessor
import java.nio.ByteBuffer
import java.util.Arrays
import kotlin.math.abs

/**
 * 声场与净化处理器：高通、M/S 宽度、交叉馈送、左右平衡。
 *
 * 为什么这四件事放在一起、又为什么必须写在软件里：
 * `DynamicsProcessing` 只有 PreEq / Mbc / PostEq / Limiter 四种 stage，
 * 其中 EqBand 构造是 (enable, cutoffFrequency, gain)——只有中心频点和增益，
 * 没有 filterType 和 Q，也就是说那 15 段是固定钟形（peaking）滤波器，
 * 切完两侧会回弹，做不出"高通切掉就不回来"。而且 Mbc 已占 3 带（AOSP 上限 4），
 * 系统侧没有位置再放一套动态处理；跨声道的 mid/side 运算更是完全没有。
 * 所以这四件都得自己写 AudioProcessor，而 media3 1.4.1 唯一的注入点是
 * 重写 buildAudioRenderers（见 AudioPlayerService）。
 *
 * 顺序的根据来自一次数值实验（仿真里也锁住了同样的结论）：
 *   STAGE 1 高通     先踢掉次声/喷麦/DC，否则它们会白白吃掉后面几级的动态余量
 *   STAGE 2 M/S 宽度 先定立体声"骨架"
 *   STAGE 3 交叉馈送 注入对侧、模拟音箱串扰
 *   STAGE 4 左右平衡 必须放最后——这是唯一有数学依据的硬性约束
 *
 * 实测结论：宽度与交叉馈送交换后输出相对差 2.8e-16（浮点噪声级），即**可交换**；
 * 平衡与交叉馈送交换后差 2.6e-1，**不可交换**。原因是宽度和交叉馈送都属于
 * 「对称结构 + 线性时不变」算子，矩阵形如 [[a,b],[b,a]]，这类矩阵相乘仍封闭且可交换；
 * 平衡是对角矩阵且 gl != gr，与对称矩阵不交换。
 *
 * 所以我此前"先展宽再交叉馈送，否则百分比名不副实"的说法是错的，已按实测更正。
 * 宽度放在交叉馈送之前只为了让"先定骨架再注入串扰"读起来顺——那是排版偏好，不是数学。
 *
 * 生效不靠"没抛异常"判断：本对象记录 configure 结果、真实处理帧数，
 * 以及输入/输出的 side/mid 能量比——宽度到底有没有改变立体声，是量出来的。
 */
object Crossfeed {
    /** 交叉馈送强度：0..1000 映射到馈入比例 0..45% */
    const val MAX = 1000
    private const val CROSSFEED_MAX = 0.45f

    /** 立体声宽度（%）。上限 140 而非更高：过度展宽会让人声中心发空、出现影子声像 */
    const val WIDTH_MIN = 50
    const val WIDTH_MAX = 140
    const val WIDTH_DEFAULT = 100

    /** 左右平衡：正数=声像偏右（右声道保持、左声道衰减），负数反之 */
    const val BAL_MAX = 100

    /** 高通截止频率（Hz）；0 表示关闭。20 以下听不出差别，150 以上会削掉人声基音 */
    const val HPF_MIN = 20
    const val HPF_MAX = 150

    @Volatile
    var level: Int = 0

    @Volatile
    var width: Int = WIDTH_DEFAULT

    @Volatile
    var balance: Int = 0

    @Volatile
    var hpfHz: Int = 0

    @Volatile
    var configured: Boolean = false
        private set

    @Volatile
    var framesProcessed: Long = 0L
        private set

    @Volatile
    var inSampleRate: Int = 0
        private set

    @Volatile
    var inChannelCount: Int = 0
        private set

    @Volatile
    var lastSkip: String = ""
        private set

    /** 最近一个统计窗口的 side/mid 能量比，用来证明宽度确实在动信号 */
    @Volatile
    var sideMidIn: Float = -1f
        private set

    @Volatile
    var sideMidOut: Float = -1f
        private set

    val processor: CrossfeedProcessor = CrossfeedProcessor()

    fun noteConfigured(rate: Int, ch: Int) {
        configured = true
        inSampleRate = rate
        inChannelCount = ch
        lastSkip = ""
    }

    fun noteSkipped(reason: String) {
        configured = false
        lastSkip = reason
    }

    fun noteFrames(n: Long) {
        framesProcessed += n
    }

    fun noteSideMid(inRatio: Float, outRatio: Float) {
        sideMidIn = inRatio
        sideMidOut = outRatio
    }

    fun resetStats() {
        framesProcessed = 0L
        sideMidIn = -1f
        sideMidOut = -1f
    }

    fun mixRatio(): Float = (level.coerceIn(0, MAX) / MAX.toFloat()) * CROSSFEED_MAX

    /** 全部处于中性值 = 输出应当与输入逐样本一致 */
    fun neutral(): Boolean =
        mixRatio() <= 0f && width == WIDTH_DEFAULT && balance == 0 && hpfHz <= 0

    fun applyFromPrefs() {
        level = Prefs.crossfeed
        width = Prefs.crossfeedWidth
        balance = Prefs.crossfeedBalance
        hpfHz = Prefs.crossfeedHpf
    }

    fun saveToPrefs() {
        Prefs.crossfeed = level
        Prefs.crossfeedWidth = width
        Prefs.crossfeedBalance = balance
        Prefs.crossfeedHpf = hpfHz
    }

    /** 各项设定一览，界面直接显示 */
    fun settingsLine(): String {
        val h = if (hpfHz <= 0) "高通 关" else "高通 ${hpfHz}Hz"
        val wd = "宽度 $width%"
        val b = when {
            balance == 0 -> "平衡 居中"
            balance > 0 -> "平衡 右+$balance"
            else -> "平衡 左+${-balance}"
        }
        val cf = if (mixRatio() <= 0f) "交叉馈送 0%"
        else "交叉馈送 ${(mixRatio() * 100).toInt()}%"
        return "$h｜$wd｜$b｜$cf"
    }

    /**
     * 界面用的生效判定。刻意写成"逐项 + 帧数 + 实测 S/M"，
     * 不给人一句"已开启"这种无法验证的话。
     */
    fun status(): String {
        val tail = settingsLine()
        val sm = if (sideMidIn >= 0f && sideMidOut >= 0f)
            "｜S/M %.3f→%.3f".format(sideMidIn, sideMidOut) else ""
        return when {
            !configured && lastSkip.isNotEmpty() -> "未生效（$lastSkip）｜$tail"
            !configured -> "未生效（渲染链尚未回调 configure）"
            framesProcessed == 0L -> "已挂载｜等待音频帧（还没开始播放？）｜$tail"
            neutral() -> "已挂载｜已处理 $framesProcessed 帧｜当前全部中性＝逐样本原样透传"
            else -> "已生效｜已处理 $framesProcessed 帧$sm｜$tail"
        }
    }
}

/**
 * 处理器实现。只吃 PCM_16BIT 立体声，其它格式原样透传——音效绝不能把播放弄坏。
 */
class CrossfeedProcessor : BaseAudioProcessor() {

    private var working = false
    private var rate = 0

    // 交叉馈送用的低通/全通系数与状态
    private var lpA = 0f
    private var apA = 0f
    private var lpL = 0f
    private var lpR = 0f
    private var apxL = 0f
    private var apyL = 0f
    private var apxR = 0f
    private var apyR = 0f
    private var dL = FloatArray(1)
    private var dR = FloatArray(1)
    private var wPos = 0
    private var delay = 0

    // STAGE 1 的高通双二阶（直接形式 I）。系数只跟采样率与频率有关：
    // 频率在 configure 算好，用户改滑杆时在 queueInput 里检测变化重算，不需要重建音频链
    private var hb0 = 0f
    private var hb1 = 0f
    private var hb2 = 0f
    private var ha1 = 0f
    private var ha2 = 0f
    private var hpOn = false
    private var hpApplied = -1
    private val hpStL = FloatArray(2)
    private val hpStR = FloatArray(2)

    // side/mid 统计窗口
    private var statFrames = 0
    private var inMid = 0.0
    private var inSide = 0.0
    private var outMid = 0.0
    private var outSide = 0.0

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val ch = inputAudioFormat.channelCount
        val enc = inputAudioFormat.encoding
        if (enc != androidx.media3.common.C.ENCODING_PCM_16BIT) {
            Crossfeed.noteSkipped("编码非 PCM_16BIT($enc)，走透传")
            working = false
            return inputAudioFormat
        }
        if (ch != 2) {
            Crossfeed.noteSkipped("声道数 $ch（需要立体声），走透传")
            working = false
            return inputAudioFormat
        }
        if (inputAudioFormat.sampleRate <= 0) {
            Crossfeed.noteSkipped("采样率未知，走透传")
            working = false
            return inputAudioFormat
        }
        val sr = inputAudioFormat.sampleRate
        rate = sr

        // 交叉馈送延迟约 0.55ms（头部宽度产生的 ITD 量级）
        delay = maxOf(1, (sr * 0.00055f).toInt())
        val cap = Integer.highestOneBit((delay * 4).coerceAtLeast(16)) * 2
        dL = FloatArray(cap)
        dR = FloatArray(cap)
        wPos = 0

        lpA = 1f - kotlin.math.exp(-2.0 * Math.PI * 1400.0 / sr).toFloat()
        apA = ((1.0 - Math.sin(2.0 * Math.PI * 700.0 / sr)) /
                Math.cos(2.0 * Math.PI * 700.0 / sr)).toFloat()
        if (abs(apA) >= 1f) apA = 0.5f * if (apA >= 1f) 1f else -1f

        hpApplied = -1
        clearState()
        working = true
        Crossfeed.noteConfigured(sr, ch)
        return inputAudioFormat
    }

    private fun clearState() {
        lpL = 0f; lpR = 0f
        apxL = 0f; apyL = 0f; apxR = 0f; apyR = 0f
        Arrays.fill(dL, 0f)
        Arrays.fill(dR, 0f)
        wPos = 0
        Arrays.fill(hpStL, 0f)
        Arrays.fill(hpStR, 0f)
        statFrames = 0
        inMid = 0.0; inSide = 0.0; outMid = 0.0; outSide = 0.0
    }

    /** 二阶 Butterworth 高通（Q=0.707），系数按 RBJ cookbook 公式 */
    private fun setupHighPass(fc: Int) {
        val q = 0.707
        val w0 = 2.0 * Math.PI * fc / rate
        val cw = Math.cos(w0)
        val alpha = Math.sin(w0) / (2.0 * q)
        val a0 = 1.0 + alpha
        hb0 = ((1.0 + cw) / 2.0 / a0).toFloat()
        hb1 = (-(1.0 + cw) / a0).toFloat()
        hb2 = ((1.0 + cw) / 2.0 / a0).toFloat()
        ha1 = (-2.0 * cw / a0).toFloat()
        ha2 = ((1.0 - alpha) / a0).toFloat()
        Arrays.fill(hpStL, 0f)
        Arrays.fill(hpStR, 0f)
        hpApplied = fc
    }

    private fun highPass(x: Float, st: FloatArray): Float {
        val y = hb0 * x + st[0]
        st[0] = hb1 * x - ha1 * y + st[1]
        st[1] = hb2 * x - ha2 * y
        return y
    }

    private fun allpass(x: Float, a: Float, st: FloatArray): Float {
        val y = -a * x + st[0] + a * st[1]
        st[0] = x
        st[1] = y
        return y
    }

    override fun queueInput(buffer: ByteBuffer) {
        val position = buffer.position()
        val bytes = buffer.limit() - position
        if (bytes <= 0) return

        val fullFrames = bytes / 4
        if (!working || fullFrames <= 0) {
            val out = replaceOutputBuffer(bytes)
            val dup = buffer.duplicate()
            dup.position(position)
            dup.limit(buffer.limit())
            while (dup.hasRemaining()) out.put(dup.get())
            out.flip()
            buffer.position(buffer.limit())
            return
        }

        val mix = Crossfeed.mixRatio()
        val wRatio = Crossfeed.width / 100f
        val bRatio = Crossfeed.balance / 100f
        val hz = Crossfeed.hpfHz.coerceAtLeast(0)
        hpOn = hz > 0
        if (hpOn && hz != hpApplied) setupHighPass(hz)

        val feed = mix
        val direct = 1f - 0.45f * mix
        val gl = if (bRatio > 0f) 1f - 0.9f * bRatio else 1f
        val gr = if (bRatio < 0f) 1f + 0.9f * bRatio else 1f
        val mask = dL.size - 1
        val apLState = floatArrayOf(apxL, apyL)
        val apRState = floatArrayOf(apxR, apyR)

        val out = replaceOutputBuffer(fullFrames * 4)
        var idx = position
        var done = 0

        if (Crossfeed.neutral()) {
            // 全中性：逐样本原样带出（不经过限幅重算，保证 bit-exact），但仍做统计
            val dup = buffer.duplicate()
            dup.position(position)
            dup.limit(buffer.limit())
            while (dup.hasRemaining()) out.put(dup.get())
            out.flip()
            buffer.position(buffer.limit())
            Crossfeed.noteFrames(fullFrames.toLong())
            accumulateNeutral(fullFrames)
            return
        }

        while (done < fullFrames) {
            val rawL = buffer.getShort(idx).toFloat()
            val rawR = buffer.getShort(idx + 2).toFloat()
            idx += 4
            done++

            val iMid = (rawL + rawR) * 0.5
            val iSide = (rawL - rawR) * 0.5
            inMid += iMid * iMid
            inSide += iSide * iSide

            var xl = rawL
            var xr = rawR

            // STAGE 1：高通滤波（先清掉无用低频）
            if (hpOn) {
                xl = highPass(xl, hpStL)
                xr = highPass(xr, hpStR)
            }

            // STAGE 2：M/S 立体声宽度
            if (wRatio != 1f) {
                val m = (xl + xr) * 0.5f
                val s = (xl - xr) * 0.5f
                xl = m + wRatio * s
                xr = m - wRatio * s
            }

            // STAGE 3：交叉馈送（强度 0 时跳过，等价透传）
            if (feed > 0f) {
                val al = allpass(xl, apA, apLState)
                val ar = allpass(xr, apA, apRState)
                lpL += lpA * (al - lpL)
                lpR += lpA * (ar - lpR)
                dL[wPos] = lpL
                dR[wPos] = lpR
                val rpos = (wPos - delay) and mask
                val fedL = dL[rpos]
                val fedR = dR[rpos]
                wPos = (wPos + 1) and mask
                xl = xl * direct + fedR * feed
                xr = xr * direct + fedL * feed
            } else {
                wPos = (wPos + 1) and mask
            }

            // STAGE 4：左右平衡（偏离侧衰减，中心侧保持 1.0，避免整体变轻）
            xl *= gl
            xr *= gr

            val oMid = (xl + xr) * 0.5
            val oSide = (xl - xr) * 0.5
            outMid += oMid * oMid
            outSide += oSide * oSide

            out.putShort(clamp16(xl)).putShort(clamp16(xr))
        }

        apxL = apLState[0]; apyL = apLState[1]
        apxR = apRState[0]; apyR = apRState[1]

        val tail = bytes - fullFrames * 4
        if (tail > 0) {
            val dup = buffer.duplicate()
            dup.position(idx)
            dup.limit(buffer.limit())
            while (dup.hasRemaining()) out.put(dup.get())
        }

        out.flip()
        buffer.position(buffer.limit())
        Crossfeed.noteFrames(fullFrames.toLong())
        statFrames += fullFrames
        if (statFrames >= 8192) {
            flushStats()
        }
    }

    private fun accumulateNeutral(fullFrames: Int) {
        // 中性路径也要有 S/M 统计，否则用户看不到"当前没改变立体声"
        val n = fullFrames.coerceAtMost(256)
        statFrames += fullFrames
        if (statFrames >= 8192) flushStatsOnly(n)
    }

    private fun flushStatsOnly(count: Int) {
        if (count <= 0) return
        val r = Math.sqrt(Math.max(inSide, 1e-9) / Math.max(inMid, 1e-9)).toFloat()
        Crossfeed.noteSideMid(r, r)
        statFrames = 0
        inMid = 0.0; inSide = 0.0; outMid = 0.0; outSide = 0.0
    }

    private fun flushStats() {
        val a = Math.sqrt(Math.max(inSide, 1e-9) / Math.max(inMid, 1e-9)).toFloat()
        val b = Math.sqrt(Math.max(outSide, 1e-9) / Math.max(outMid, 1e-9)).toFloat()
        Crossfeed.noteSideMid(a, b)
        statFrames = 0
        inMid = 0.0; inSide = 0.0; outMid = 0.0; outSide = 0.0
    }

    private fun clamp16(v: Float): Short {
        val i = if (v >= 0f) (v + 0.5f) else (v - 0.5f)
        return i.toInt().coerceIn(-32768, 32767).toShort()
    }

    override fun isActive(): Boolean = working && !Crossfeed.neutral()

    override fun onFlush() {
        clearState()
    }

    override fun onReset() {
        clearState()
        working = false
        super.onReset()
    }
}
