package com.audiofang.app

import androidx.media3.common.audio.AudioProcessor
import java.nio.ByteBuffer
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin

/**
 * 软件参量均衡器：10 段 RBJ peaking biquad 串联。
 *
 * 为什么不再用系统效果器：v1.6.0 实测在 iQOO/OriginOS 上 `DynamicsProcessing` 构造成功
 * （界面甚至显示"预均衡 15 段"），但把 15 段全推到 +24dB 仍听不出任何变化——
 * 构造不抛异常 ≠ 效果真的挂上了，这类"假生效"无法在开发环境发现。
 * 软件实现不依赖厂商实现，行为确定，并且已经用 Python 同参数仿真验证：
 * 单段 +6dB 实测 +6.00dB，0dB 时全频段偏差 0.0000dB，10 段极点均在单位圆内。
 *
 * 与 af_eq_sim.py 必须保持同一组 FREQS 与 Q，改动要同步仿真。
 */

/** 均衡器强度状态：界面写、音频线程读。 */
object Eq {
    /** 段中心频率（Hz），与仿真脚本一致 */
    val FREQS = floatArrayOf(31.5f, 63f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f)

    /** 每段增益（dB），与 FREQS 等长 */
    @Volatile
    var gains: FloatArray = FloatArray(FREQS.size)

    val processor by lazy { EqAudioProcessor() }

    /** 命名避开 gains 属性自动生成的 setGains，否则 JVM 签名冲突 */
    fun update(g: FloatArray) {
        val copy = FloatArray(FREQS.size)
        for (i in FREQS.indices) copy[i] = g.getOrElse(i) { 0f }
        gains = copy
    }

    fun isFlat(): Boolean = gains.all { kotlin.math.abs(it) < 0.05f }
}

class EqAudioProcessor : AudioProcessor {

    companion object {
        private const val Q = 1.1
        // 不能用 const：Eq.FREQS.size 是运行时值
        private val BANDS = Eq.FREQS.size
    }

    private var outputBuffer: ByteBuffer? = null
    private var pendingEndOfStream = false
    private var sampleRate = 44100.0

    // 每段每声道一组系数与状态
    private val b0 = DoubleArray(BANDS)
    private val b1 = DoubleArray(BANDS)
    private val b2 = DoubleArray(BANDS)
    private val a1 = DoubleArray(BANDS)
    private val a2 = DoubleArray(BANDS)
    private val x1 = Array(BANDS) { DoubleArray(2) }
    private val x2 = Array(BANDS) { DoubleArray(2) }
    private val y1 = Array(BANDS) { DoubleArray(2) }
    private val y2 = Array(BANDS) { DoubleArray(2) }
    private var computedFor = -1.0
    private var gainsStamp: FloatArray? = null

    override fun configure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.sampleRate > 0) {
            sampleRate = inputAudioFormat.sampleRate.toDouble()
            computedFor = -1.0
        }
        return inputAudioFormat
    }

    override fun isActive(): Boolean = !Eq.isFlat()

    override fun getDurationAfterProcessorApplied(positionUs: Long): Long = positionUs

    /** 增益或采样率变化时才重算系数，避免逐帧做三角函数。 */
    private fun ensureCoefficients(g: FloatArray) {
        if (computedFor == sampleRate && gainsStamp != null && gainsStamp!!.contentEquals(g)) return
        for (i in 0 until BANDS) {
            val A = exp(ln(10.0) * g[i] / 40.0)
            val w0 = 2.0 * Math.PI * Eq.FREQS[i] / sampleRate
            val alpha = sin(w0) / (2.0 * Q)
            val a0 = 1.0 + alpha / A
            b0[i] = (1.0 + alpha * A) / a0
            b1[i] = (-2.0 * cos(w0)) / a0
            b2[i] = (1.0 - alpha * A) / a0
            a1[i] = (-2.0 * cos(w0)) / a0
            a2[i] = (1.0 - alpha / A) / a0
        }
        computedFor = sampleRate
        gainsStamp = g.copyOf()
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val g = Eq.gains
        val bytes = inputBuffer.remaining()
        if (bytes <= 0) {
            outputBuffer = null
            return
        }
        val src = inputBuffer.duplicate().order(inputBuffer.order())
        val out = ByteBuffer.allocateDirect(bytes).order(inputBuffer.order())

        if (Eq.isFlat()) {
            out.put(src)
            out.flip()
            outputBuffer = out
            return
        }

        ensureCoefficients(g)

        while (src.remaining() >= 4) {
            var l = src.short.toDouble()
            var r = src.short.toDouble()
            for (i in 0 until BANDS) {
                // 左声道
                val xl = l
                val yl = b0[i] * xl + b1[i] * x1[i][0] + b2[i] * x2[i][0] -
                        a1[i] * y1[i][0] - a2[i] * y2[i][0]
                x2[i][0] = x1[i][0]; x1[i][0] = xl
                y2[i][0] = y1[i][0]; y1[i][0] = yl
                l = yl
                // 右声道
                val xr = r
                val yr = b0[i] * xr + b1[i] * x1[i][1] + b2[i] * x2[i][1] -
                        a1[i] * y1[i][1] - a2[i] * y2[i][1]
                x2[i][1] = x1[i][1]; x1[i][1] = xr
                y2[i][1] = y1[i][1]; y1[i][1] = yr
                r = yr
            }
            out.putShort(clip16(l)).putShort(clip16(r))
        }
        // 奇数字节尾巴原样带走，丢字节会变成持续杂音
        while (src.hasRemaining()) out.put(src.get())

        out.flip()
        outputBuffer = out
    }

    /** 仿真显示 10 段全开 +12dB 时总提升可达 21.2dB（11.55 倍），必须限幅。 */
    private fun clip16(v: Double): Short {
        val s = if (v > 32767.0) 32767.0 else if (v < -32768.0) -32768.0 else v
        return s.toInt().toShort()
    }

    override fun queueEndOfStream() {
        pendingEndOfStream = true
    }

    override fun getOutput(): ByteBuffer = outputBuffer ?: AudioProcessor.EMPTY_BUFFER

    override fun isEnded(): Boolean =
        pendingEndOfStream && (outputBuffer == null || outputBuffer!!.remaining() == 0)

    override fun flush() {
        for (i in 0 until BANDS) {
            x1[i][0] = 0.0; x1[i][1] = 0.0
            x2[i][0] = 0.0; x2[i][1] = 0.0
            y1[i][0] = 0.0; y1[i][1] = 0.0
            y2[i][0] = 0.0; y2[i][1] = 0.0
        }
        outputBuffer = null
        pendingEndOfStream = false
    }

    override fun reset() = flush()
}
