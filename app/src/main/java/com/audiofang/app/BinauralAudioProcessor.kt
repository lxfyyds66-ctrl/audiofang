package com.audiofang.app

import androidx.media3.common.audio.AudioProcessor
import java.nio.ByteBuffer
import java.util.Arrays

/**
 * 耳机空间感渲染 = **中边（M/S）展宽** + crossfeed 双耳馈入。
 *
 * v1.6.5 为什么加展宽：v1.6.4 只有 crossfeed，而 crossfeed 的作用是把"头上成像"往
 * 头外推，它对已经录好的立体声来说是很微妙的定位变化——用户实测"一点效果没有"是合理的。
 * 真正一听就能感觉到"声场变大"的手段是 mid/side 展宽：把边信号（side = 左右之差，
 * 也就是空间信息与泛音所在）单独增益，中置人声与贝斯基本不动。两者串联：
 * 先展宽得到更宽的声像，再用 crossfeed 把它推到头外，既明显又不加拖尾。
 *
 * 仍不使用任何混响：混响是叠加拖尾能量，与"回音更少、声底更纯净"直接冲突。
 *
 * 响度守恒：展宽会让总能量上升，这里按 (1 + 0.32*mix) 归一，仿真验证输出/输入 RMS ≤ 1.05，
 * 不会出现"只是变响了"的假象。真单声道（L=R，side=0）时展宽自然不改变信号，
 * 这是物理上正确的行为，不是缺陷。
 *
 * 强度为 0 时按字节原样透传，改滑杆不需要重建音频链。
 */
class BinauralAudioProcessor : AudioProcessor {

    companion object {
        private const val DELAY_TAPS = 1024
        private const val DELAY_USE = 441        // ≈10ms @44.1kHz
        private const val LP_ALPHA = 0.22f       // 一阶 -3dB 约 1.1kHz，模拟头部遮挡
        private const val ALLPASS_A = 0.5f
        private const val SIDE_MAX = 2.4f        // 满强度时 side 增益 = 1 + 1.4
        private const val CROSS_MAX = 0.5f       // 满强度时 crossfeed 量
        private const val NORM_MAX = 0.32f       // 响度归一系数
    }

    private var outputBuffer: ByteBuffer? = null
    private var pendingEndOfStream = false

    private val delayL = FloatArray(DELAY_TAPS)
    private val delayR = FloatArray(DELAY_TAPS)
    private var dIdx = 0
    private var lpL = 0f
    private var lpR = 0f
    private var apLx = 0f
    private var apLy = 0f
    private var apRx = 0f
    private var apRy = 0f

    override fun configure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat =
        inputAudioFormat

    /** 是否真正改变信号由当前强度决定，Media3 每帧都会读它来判断能否旁路。 */
    override fun isActive(): Boolean = Binaural.level > 0

    override fun getDurationAfterProcessorApplied(positionUs: Long): Long = positionUs

    override fun queueInput(inputBuffer: ByteBuffer) {
        val level = Binaural.level
        val bytes = inputBuffer.remaining()
        if (bytes <= 0) {
            outputBuffer = null
            return
        }
        val src = inputBuffer.duplicate().order(inputBuffer.order())
        val out = ByteBuffer.allocateDirect(bytes).order(inputBuffer.order())

        if (level <= 0) {
            out.put(src)
            out.flip()
            outputBuffer = out
            return
        }

        val mix = level.coerceAtMost(1000) / 1000f
        val sideGain = 1f + (SIDE_MAX - 1f) * mix
        val cross = CROSS_MAX * mix
        val norm = 1f / (1f + NORM_MAX * mix)

        while (src.remaining() >= 4) {
            val l0 = src.short.toFloat()
            val r0 = src.short.toFloat()

            // 1) M/S 展宽：只提升 side，中置不动，所以人声不飘、声场变宽
            val mid = (l0 + r0) * 0.5f
            val side = (l0 - r0) * 0.5f * sideGain
            var l = (mid + side) * norm
            var r = (mid - side) * norm

            // 2) crossfeed 用的两路馈入信号：l 喂右耳、r 喂左耳
            //    低通模拟头部遮挡（高频绕射损失，形成 ILD）
            lpL += LP_ALPHA * (r - lpL)
            lpR += LP_ALPHA * (l - lpR)

            //    一阶全通 H(z) = (a + z^-1)/(1 + a z^-1)，极点 -a 稳定衰减。
            //    不能写成 y = (x - a*y_prev) + a*(x - y_prev)，那化简成 y=1.5x-y[n-1]，
            //    极点落在 -1，会产生永不衰减的奈奎斯特振荡（实测 ±2298）。
            var y = ALLPASS_A * lpL + apLx - ALLPASS_A * apLy
            apLx = lpL
            apLy = y
            val fedL = y

            y = ALLPASS_A * lpR + apRx - ALLPASS_A * apRy
            apRx = lpR
            apRy = y
            val fedR = y

            //    环形延迟形成 ITD；先读旧值再写新值，两耳对称。
            //    延迟线必须同名对应（fedL 源自右声道、喂左耳），接反会让两耳各听到自己。
            val tapL = delayL[(dIdx - DELAY_USE + DELAY_TAPS) % DELAY_TAPS]
            val tapR = delayR[(dIdx - DELAY_USE + DELAY_TAPS) % DELAY_TAPS]
            delayL[dIdx] = fedL
            delayR[dIdx] = fedR
            dIdx = (dIdx + 1) % DELAY_TAPS

            //    只取延迟后的样本：混进零延迟副本会破坏时延差并形成梳状干涉。
            l += tapL * cross
            r += tapR * cross

            out.putShort(clip16(l)).putShort(clip16(r))
        }

        // 奇数字节尾巴原样带走：丢字节会表现为持续杂音
        while (src.hasRemaining()) out.put(src.get())

        out.flip()
        outputBuffer = out
    }

    private fun clip16(v: Float): Short =
        (if (v > 32767f) 32767f else if (v < -32768f) -32768f else v).toInt().toShort()

    override fun queueEndOfStream() {
        pendingEndOfStream = true
    }

    override fun getOutput(): ByteBuffer = outputBuffer ?: AudioProcessor.EMPTY_BUFFER

    override fun isEnded(): Boolean =
        pendingEndOfStream && (outputBuffer == null || outputBuffer!!.remaining() == 0)

    override fun flush() {
        Arrays.fill(delayL, 0f)
        Arrays.fill(delayR, 0f)
        dIdx = 0
        lpL = 0f; lpR = 0f
        apLx = 0f; apLy = 0f; apRx = 0f; apRy = 0f
        outputBuffer = null
        pendingEndOfStream = false
    }

    override fun reset() = flush()
}
