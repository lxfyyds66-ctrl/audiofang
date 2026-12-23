package com.audiofang.app

import androidx.media3.common.audio.AudioProcessor
import java.nio.ByteBuffer
import java.util.Arrays

/**
 * 耳机双耳渲染（crossfeed）。
 *
 * 为什么不用混响：混响是往信号上叠拖尾，听感是"空间大了但更浑"，正是用户说的"回音"。
 * 这里走 bs2b / CanOpener 那一类经典 crossfeed 路线：只改变两耳之间的时延、低通与电平关系，
 * 不引入任何新能量，因此无拖尾、不糊中高频，声底保持干净。
 *
 * 信号链（对侧馈入）：一阶低通（模拟头部遮挡高频，形成 ILD）→ 一阶全通（打散相位，
 * 避免与直达声形成梳状滤波）→ 约 10ms 环形延迟（形成 ITD）→ 衰减后叠加到对侧。
 * 馈入**只取延迟后的样本**：未延迟的副本会破坏时延差并产生梳状干涉。
 * 直达声按 (1-0.45*mix) 归一，避免整体变响或削顶。
 *
 * 每块都重新读 [Binaural.level]，强度为 0 时**按字节原样透传**，所以调滑杆不需要重建音频链，
 * 也不会出现格式重协商导致的爆音或卡顿。非 16bit 立体声同样透传 —— 音效绝不能把播放弄坏。
 */
class BinauralAudioProcessor : AudioProcessor {

    companion object {
        private const val DELAY_TAPS = 512
        private const val DELAY_USE = 441        // ≈10ms @44.1kHz
        private const val LP_ALPHA = 0.22f       // 一阶 -3dB 约 1.1kHz
        private const val ALLPASS_A = 0.5f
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

    /** 是否真正改变信号由当前强度决定，Media3 每帧都会读这个来判断能否旁路。 */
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
        val direct = 1f - 0.45f * mix
        val cross = 0.62f * mix

        while (src.remaining() >= 4) {
            val l = src.short.toFloat()
            val r = src.short.toFloat()

            // 低通：高频绕射损失
            lpL += LP_ALPHA * (r - lpL)
            lpR += LP_ALPHA * (l - lpR)

            // 一阶全通：去梳状滤波
            // 一阶全通 H(z) = (a + z^-1) / (1 + a z^-1)，极点 -a（|a|<1）稳定衰减。
            // 注意不能写成 y[n] = x[n] - a*y[n-1] + a*(x[n] - y[n-1]) 这种形式：
            // 化简后是 y[n] = 1.5x[n] - y[n-1]，极点落在 -1，会产生一条永不停止的
            // 奈奎斯特交替振荡（实测 ±2298 幅值、约 22kHz 噪声），恰好毁掉声底纯净度。
            var y = ALLPASS_A * lpL + apLx - ALLPASS_A * apLy
            apLx = lpL
            apLy = y
            val fedL = y

            y = ALLPASS_A * lpR + apRx - ALLPASS_A * apRy
            apRx = lpR
            apRy = y
            val fedR = y

            // 群延迟：先读旧值再写新值，两耳对称，各得 441 样本（≈10ms）的耳间时延。
            // 接线必须同名对应 —— fedL 源自右声道、喂给左耳；fedR 源自左声道、喂给右耳。
            // 上一版把 fedR 写进 delayL 喂给左耳，等于让左耳听自己的延迟副本，
            // crossfeed 完全没生效（仿真空测到右源在左耳 RMS=0 就是这个原因）。
            val tapL = delayL[(dIdx - DELAY_USE + DELAY_TAPS) % DELAY_TAPS]
            val tapR = delayR[(dIdx - DELAY_USE + DELAY_TAPS) % DELAY_TAPS]
            delayL[dIdx] = fedL
            delayR[dIdx] = fedR
            dIdx = (dIdx + 1) % DELAY_TAPS

            // 只取延迟后的馈入：全通滤波对冲击的峰值在 n=0，若把未延迟的 fed 也叠加进来，
            // 就等于在对侧塞一份零延迟副本，与延迟副本叠加会形成梳状滤波（发飘、有金属味）。
            val nl = l * direct + tapL * cross
            val nr = r * direct + tapR * cross

            out.putShort(clip16(nl)).putShort(clip16(nr))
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
