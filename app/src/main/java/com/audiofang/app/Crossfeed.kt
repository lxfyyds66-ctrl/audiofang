package com.audiofang.app

import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.audio.AudioProcessor
import java.nio.ByteBuffer
import java.util.Arrays
import kotlin.math.abs

/**
 * 交叉馈送（crossfeed）：给耳机听的。
 *
 * 为什么需要：耳机把左声道只送进左耳、右声道只送进右耳，声像会"钉在脑袋里"。
 * 真实音箱听音时，左耳也会收到右音箱的声音（延迟约 0.3~0.7ms、高频被头部遮挡而衰减）。
 * crossfeed 就是把对侧声道做「低通 + 全通 + 延迟」后按小比例馈入本侧，让声像从颅内
 * 移到头外，听感更接近音箱，长时间听不容易累。
 *
 * 刻意不做的事：
 * 1) 不引入混响。混响是往信号上叠拖尾，听感是"空间大了但更浑"，这是 ASMR/近讲场景要避免的。
 * 2) 强度为 0 时**逐字节原样透传**，所以调滑杆不需要重建音频链，也不会有爆音。
 * 3) 只吃 16bit 立体声。其它格式（浮点、单声道、多声道）**原样透传**——音效绝不能把播放弄坏。
 *
 * 生效与否不靠"没抛异常"判断：本对象同时记录 configure 结果与真实处理过的帧数，
 * 界面直接显示，避免历史上那种"以为生效其实没挂上"的误判。
 */
object Crossfeed {
    /** 0..1000 对应馈入比例 0..1（乘上内部上限 CROSSFEED_MAX） */
    const val MAX = 1000
    private const val CROSSFEED_MAX = 0.45f

    @Volatile
    var level: Int = 0

    /** configure 成功过（= 处理器真的在渲染链上且收到了受支持的格式） */
    @Volatile
    var configured: Boolean = false
        private set

    /** 被本处理器真正加工过的音频帧数（立体声一帧=左右各一样本） */
    @Volatile
    var framesProcessed: Long = 0L
        private set

    /** configure 时拿到的采样率与声道数 */
    @Volatile
    var inSampleRate: Int = 0
        private set

    @Volatile
    var inChannelCount: Int = 0
        private set

    /** 上一次 configure 被拒的原因（不合规格式走透传，不算失败） */
    @Volatile
    var lastSkip: String = ""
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

    fun resetStats() {
        framesProcessed = 0L
    }

    /**
     * 界面用的生效判定。三态，不含糊：
     * 未挂载 / 已挂载但没数据流过 / 真的在加工。
     */
    fun status(): String {
        val mix = mixRatio()
        return when {
            !configured && lastSkip.isNotEmpty() -> "未生效（$lastSkip）"
            !configured -> "未生效（渲染链尚未回调 configure）"
            framesProcessed == 0L -> "已挂载｜等待音频帧（还没开始播放？）"
            mix <= 0f -> "已挂载｜已处理 ${framesProcessed} 帧｜强度 0＝原样透传"
            else -> "已生效｜已处理 ${framesProcessed} 帧｜馈入比例 ${(mix * 100).toInt()}%"
        }
    }

    fun mixRatio(): Float = (level.coerceIn(0, MAX) / MAX.toFloat()) * CROSSFEED_MAX

    fun applyFromPrefs() {
        level = Prefs.crossfeed
    }
}

/**
 * 处理器实现。挂在 Media3 的 audio processor 链上（见 AudioPlayerService 的
 * buildAudioRenderers 重写）。
 *
 * 每帧处理链（对侧馈入）：一阶全通（打散相位、避免梳状干涉）→ 一阶低通（模拟头部
 * 遮挡高频衰减）→ 环形延迟线（形成时间差）→ 衰减后叠加到对侧耳。
 * 馈入**只取延迟线里的样本**：未延迟的副本会破坏时间差并产生梳状滤波。
 * 直达声按 (1-feed) 归一，避免整体变响或削顶。
 */
class CrossfeedProcessor : BaseAudioProcessor() {

    private var working = false

    // 一阶系数
    private var lpA = 0f          // 低通：头部遮挡
    private var apA = 0f          // 全通系数

    // 每声道状态
    private var lpL = 0f
    private var lpR = 0f
    private var apxL = 0f
    private var apyL = 0f
    private var apxR = 0f
    private var apyR = 0f

    // 环形延迟线
    private var dL = FloatArray(1)
    private var dR = FloatArray(1)
    private var w = 0
    private var delay = 0

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val ch = inputAudioFormat.channelCount
                val enc = inputAudioFormat.encoding
        if (enc != androidx.media3.common.C.ENCODING_PCM_16BIT) {
            Crossfeed.noteSkipped("编码非 PCM_16BIT($enc)，走透传")
            working = false
            return inputAudioFormat
        }
        if (inputAudioFormat.channelCount != 2) {
            Crossfeed.noteSkipped("声道数 ${inputAudioFormat.channelCount}（需要立体声），走透传")
            working = false
            return inputAudioFormat
        }
        if (inputAudioFormat.sampleRate <= 0) {
            Crossfeed.noteSkipped("采样率未知，走透传")
            working = false
            return inputAudioFormat
        }
        val sr = inputAudioFormat.sampleRate

        // 时间差：约 0.55ms（crossfeed 经典值，对应头部宽度产生的 ITD 下界）
        delay = maxOf(1, (sr * 0.00055f).toInt())
        val cap = Integer.highestOneBit((delay * 4).coerceAtLeast(16)) * 2
        dL = FloatArray(cap)
        dR = FloatArray(cap)
        w = 0

        // 低通截止约 1.4kHz：高频被头部遮挡更多
        val fcLp = 1400f
        lpA = 1f - kotlin.math.exp(-2.0 * Math.PI * fcLp / sr).toFloat()

        // 一阶全通，转折约 700Hz：只做相位散射，不增能量、不产生永久振铃
        val fcAp = 700f
        apA = ((1.0 - Math.sin(2.0 * Math.PI * fcAp / sr)) /
                Math.cos(2.0 * Math.PI * fcAp / sr)).toFloat()
        // 数值保护：|a| 必须 < 1，否则全通发散
        if (abs(apA) >= 1f) apA = 0.5f * if (apA >= 1f) 1f else -1f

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
        w = 0
    }

    /** 一阶全通：y[n] = -a*x[n] + x[n-1] + a*y[n-1]（极点在原点、零点在 z=-1，恒稳定） */
    private fun allpass(x: Float, a: Float, state: FloatArray): Float {
        // state[0]=x[n-1], state[1]=y[n-1]
        val y = -a * x + state[0] + a * state[1]
        state[0] = x
        state[1] = y
        return y
    }

    override fun queueInput(buffer: ByteBuffer) {
        val position = buffer.position()
        val bytes = buffer.limit() - position
        if (bytes <= 0) return

        if (!working) {
            // 透传：整块原样搬到输出，绝不吞字节（否则时长与格式都会错）
            val out = replaceOutputBuffer(bytes)
            val dup = buffer.duplicate()
            dup.position(position)
            dup.limit(buffer.limit())
            while (dup.hasRemaining()) out.put(dup.get())
            out.flip()
            buffer.position(buffer.limit())
            return
        }

        val fullFrames = bytes / 4
        if (fullFrames == 0) {
            // 不足一帧：原样搬运，保证不丢字节也不产生半样本
            val out = replaceOutputBuffer(bytes)
            val dup = buffer.duplicate()
            dup.position(position)
            dup.limit(buffer.limit())
            while (dup.hasRemaining()) out.put(dup.get())
            out.flip()
            buffer.position(buffer.limit())
            return
        }

        val out = replaceOutputBuffer(fullFrames * 4)
        val mix = Crossfeed.mixRatio()
        val feed = mix
        val direct = 1f - 0.45f * mix

        val apLState = floatArrayOf(apxL, apyL)
        val apRState = floatArrayOf(apxR, apyR)
        val mask = dL.size - 1

        var idx = position
        var done = 0
        while (done < fullFrames) {
            val xl = buffer.getShort(idx).toFloat()
            val xr = buffer.getShort(idx + 2).toFloat()
            idx += 4
            done++

            if (mix <= 0f) {
                out.putShort(clamp16(xl)).putShort(clamp16(xr))
                continue
            }

            // 对侧馈入路径：全通 → 低通 → 延迟
            val al = allpass(xl, apA, apLState)
            val ar = allpass(xr, apA, apRState)
            lpL += lpA * (al - lpL)
            lpR += lpA * (ar - lpR)

            // 写入本侧路径，读延迟后的样本作为馈入对侧的信号
            dL[w] = lpL
            dR[w] = lpR
            val rpos = (w - delay) and mask
            val fedL = dL[rpos]
            val fedR = dR[rpos]
            w = (w + 1) and mask

            // 左耳 = 直达左 + 馈入（延迟后的右）；右耳对称
            val ol = xl * direct + fedR * feed
            val or = xr * direct + fedL * feed
            out.putShort(clamp16(ol)).putShort(clamp16(or))
        }

        apxL = apLState[0]; apyL = apLState[1]
        apxR = apRState[0]; apyR = apRState[1]

        // 尾部不足一帧的杂字节：原样带出，绝不丢
        val tail = bytes - fullFrames * 4
        if (tail > 0) {
            val dup = buffer.duplicate()
            dup.position(idx)
            dup.limit(buffer.limit())
            while (dup.hasRemaining()) out.put(dup.get())
        }

        out.flip()
        buffer.position(buffer.limit())
        Crossfeed.noteFrames(done.toLong())
    }

    private fun clamp16(v: Float): Short {
        val i = if (v >= 0f) (v + 0.5f) else (v - 0.5f)
        return i.toInt().coerceIn(-32768, 32767).toShort()
    }

    override fun isActive(): Boolean = working && Crossfeed.mixRatio() > 0f

    override fun onFlush() {
        clearState()
    }

    override fun onReset() {
        clearState()
        working = false
        super.onReset()
    }
}
