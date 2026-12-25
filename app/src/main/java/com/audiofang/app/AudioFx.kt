package com.audiofang.app

import android.content.Context
import android.media.audiofx.DynamicsProcessing
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 音效：均衡器 + 动态处理组合，全部走 DynamicsProcessing（API 28+，本工程 minSdk 29）。
 *
 * 纪律（v1.6.2 / v1.6.3 两轮误判换来的）：
 * 1) stage 与段数必须在构造 Config 时就声明对，事后改会被设备拒绝
 *    （真机报过 "PreEqBandCount changed from 2 to 5"、"PostEqBandCount changed from 0 to 5"）。
 * 2) 任何 stage 是否真的生效，一律以 `effect.config` 回读为准，绝不拿"没抛异常"当证据。
 * 3) v1.7.2 新加的多带压缩 / 限幅是**叠加能力**：探测失败就退回纯 EQ，
 *    绝不允许为了新功能把已经验证可用的 EQ 弄回退。
 * 4) android-34 的 stub 里没有 `Deesser`，也读不到 `maxBandSamplingRate`。所以齿音抑制
 *    只能用「高频带压缩」近似，分频点只能按候选组试探——这两点都必须如实写进界面与文档。
 */
object AudioFx {
    private const val TAG = "AudioFx"

    /** 段数从多到少试探，取设备接受的第一个 */
    private val CANDIDATES = listOf(
        15 to floatArrayOf(25f, 40f, 63f, 100f, 160f, 250f, 400f, 630f,
            1000f, 1600f, 2500f, 4000f, 6300f, 10000f, 16000f),
        10 to floatArrayOf(31.5f, 63f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f),
        5 to floatArrayOf(63f, 250f, 1000f, 4000f, 16000f)
    )

    /**
     * 多带压缩的分频点候选（低 / 中 / 高 三带，最后一带截止频率必须最大）。
     * 设备不让我们读 maxBandSamplingRate，只能从大到小试，以回读为准。
     */
    private val MBC_CANDIDATES = listOf(
        floatArrayOf(160f, 4000f, 12000f),
        floatArrayOf(160f, 3500f, 8000f),
        floatArrayOf(120f, 3000f, 6000f),
        floatArrayOf(120f, 2500f, 4500f)
    )

    private const val GAIN_LO = -24f
    private const val GAIN_HI = 24f

    data class Profile(
        val name: String,
        val gains: FloatArray,
        val bass: Int,          // 已停用，仅为兼容旧存档
        val surround: Int
    )

    /** 单个压缩带的参数（时间单位：毫秒，增益/阈值单位：dB） */
    private data class BandSpec(
        val threshold: Float, val ratio: Float, val attack: Float, val release: Float,
        val knee: Float, val gate: Float, val expRatio: Float,
        val preGain: Float, val postGain: Float
    )

    /** 一套「处理组合」= 三个频带的压缩参数 + 限幅器参数 */
    /** off=true 表示"不做动态处理"：带与限幅全部写成 disabled，而不是靠 ratio=1 装没生效 */
    private class StyleSpec(
        val low: BandSpec, val mid: BandSpec, val high: BandSpec,
        val limThreshold: Float, val limRatio: Float,
        val limAttack: Float, val limRelease: Float, val limPostGain: Float,
        val off: Boolean = false
    )

    /**
     * 组装单带参数。
     *
     * gt（噪声门）默认 -90 而不是更低：AOSP 对 MbcBand 的 noiseGateThreshold 校验区间是
     * -100..0，写 -120 会在构造时直接抛 IllegalArgumentException，整个组合就静默失效。
     * 同时它必须低于该带 threshold，否则同样被拒。
     */
    private fun b(th: Float, rt: Float, at: Float, rl: Float, kn: Float = 3f,
                  gt: Float = -90f, ex: Float = 1f, pg: Float = 0f, og: Float = 0f) =
        BandSpec(th, rt, at, rl, kn, gt, ex, pg, og)

    /**
     * 处理组合定义。分频点由设备接受的那组决定，这里只定"这条带怎么处理"。
     *
     * 近讲ASMR 的设计意图：低频带压掉贴近麦克风时的轰鸣与喷气，中频带轻度均衡让耳语
     * 更实，高频带用较低阈值 + 较高压缩比做齿音抑制（≈ de-esser 的分频压缩做法），
     * 限幅器把突然的敲击峰值收住。**它不产生 ASMR 素材本身**，只改变听感倾向。
     */
    private val STYLES: Map<String, StyleSpec> = mapOf(
        "关闭" to StyleSpec(
            b(-20f, 1f, 20f, 180f), b(-20f, 1f, 20f, 180f), b(-20f, 1f, 20f, 180f),
            -1f, 1f, 5f, 100f, 0f, off = true),
        "人声" to StyleSpec(
            b(-34f, 3f, 30f, 220f), b(-20f, 2.5f, 12f, 180f, pg = 1f),
            b(-26f, 4f, 5f, 150f), -3f, 10f, 4f, 120f, 0f),
        "器乐" to StyleSpec(
            b(-30f, 2f, 40f, 260f), b(-18f, 1.8f, 20f, 300f),
            b(-22f, 2f, 8f, 200f), -2f, 6f, 6f, 160f, 0f),
        "低噪" to StyleSpec(
            b(-30f, 2f, 40f, 300f, gt = -60f, ex = 1.6f), b(-22f, 2f, 25f, 350f),
            b(-28f, 3f, 6f, 220f), -4f, 8f, 6f, 200f, 0f),
        "夜间" to StyleSpec(
            b(-30f, 4f, 25f, 250f, pg = 2f), b(-22f, 3f, 15f, 250f, pg = 2.5f),
            b(-24f, 4f, 5f, 180f, pg = 1.5f), -6f, 12f, 3f, 120f, -2f),
        "近讲ASMR" to StyleSpec(
            b(-32f, 4f, 25f, 260f, pg = -1.5f), b(-24f, 2.2f, 15f, 260f, pg = 1f),
            b(-28f, 6f, 3f, 120f, kn = 6f), -4f, 10f, 3f, 120f, 0f)
    )

    val styleNames: List<String> = listOf("关闭", "人声", "器乐", "低噪", "夜间", "近讲ASMR")

    private var dp: DynamicsProcessing? = null
    private var freqs: FloatArray = FloatArray(0)
    private var sessionId = 0

    /** 设备实际把 EQ 放在哪个 stage：由回读决定，不猜 */
    private var usePost = false

    /** 叠加能力是否被本机接受：同样只认回读 */
    private var mbcOn = false
    private var limiterOn = false
    private var mbcCutoffs: FloatArray = FloatArray(0)

    /** 自检结论，直接显示在界面上；不要再用"没报错"当生效证据 */
    var selfCheck: String = "未初始化"
        private set

    /** 组合处理的自检结论（单独一行，避免和 EQ 的结论混在一句里看不清） */
    var styleSelfCheck: String = "未初始化"
        private set

    val engineLabel: String
        get() = if (dp == null) "DynamicsProcessing 不可用（$selfCheck）"
        else "DynamicsProcessing ${if (usePost) "PostEq" else "PreEq"} ${freqs.size} 段｜$selfCheck"

    fun supported(): Boolean = dp != null
    fun bandCount(): Int = freqs.size
    fun levelRangeDb(): Pair<Float, Float> = GAIN_LO to GAIN_HI
    fun enhancedSupported(): Boolean = mbcOn && limiterOn
    fun styleName(): String = Prefs.soundStyle
    fun styleLabel(): String {
        if (!enhancedSupported()) return "组合处理：本机未接受，仅 EQ 生效"
        return "组合处理：多带压缩 + 限幅｜分频 ${mbcCutoffs.joinToString("/") { it.toInt().toString() }}Hz"
    }

    fun bandLabels(): List<String> = freqs.map { hz ->
        if (hz >= 1000f) String.format("%.1fk", hz / 1000f)
        else hz.toString().removeSuffix(".0")
    }

    fun attach(id: Int) {
        if (id == 0) {
            selfCheck = "audioSessionId=0（播放器还没建 AudioTrack）"
            return
        }
        if (id == sessionId && dp != null) {
            apply(current())
            return
        }
        release()
        sessionId = id
        dp = openDp(id)
        apply(current())
    }

    /**
     * 打开设备接受的 EQ（并在可能时叠加多带压缩与限幅）。
     *
     * Config.Builder 的九个位置参数描述符是 IIZIZIZIZ，两轮真机报错把它的确切含义钉死了：
     *   (variant, channelCount, preEqInUse, preEqBandCount, mbcInUse, mbcBandCount,
     *    postEqInUse, postEqBandCount, limiterInUse)
     * 段数必须在构造时就声明对，之后再改会被拒。
     *
     * 试探顺序是刻意的：同一 stage/段数下，先试「EQ+Mbc+Limiter」，
     * 一旦构造或回读有任何不符，立刻退回「只有 EQ」再试一次——
     * 已验证可用的 EQ 永远是保底，不允许被新功能带崩。
     */
    private fun openDp(id: Int): DynamicsProcessing? {
        var lastErr = ""
        for (post in listOf(false, true)) {
            for ((bands, table) in CANDIDATES) {
                // 先试带叠加能力的配置，再试纯 EQ
                for (withEnh in listOf(true, false)) {
                    val d = runCatching {
                        buildOne(id, post, bands, table, withEnh, lastErrIn = { lastErr = it })
                    }.getOrNull()
                    if (d != null) return d
                }
            }
        }
        selfCheck = "设备未接受任何 EQ 架构（" + lastErr + "）"
        styleSelfCheck = "组合处理未启用"
        return null
    }

    private fun buildOne(
        id: Int, post: Boolean, bands: Int, table: FloatArray,
        withEnh: Boolean, lastErrIn: (String) -> Unit
    ): DynamicsProcessing? {
        // 叠加模式下，分频点候选逐个试；纯 EQ 只走一次
        val cutoffList: List<FloatArray?> = if (withEnh) MBC_CANDIDATES else listOf(null)
        for (cut in cutoffList) {
            val d = runCatching {
                val mbcCount = if (withEnh) 3 else 0
                val cfg = DynamicsProcessing.Config.Builder(
                    DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                    2,                                 // channelCount
                    if (post) false else true,         // preEqInUse
                    if (post) 0 else bands,            // preEqBandCount
                    withEnh, mbcCount,                 // mbcInUse / mbcBandCount
                    if (post) true else false,         // postEqInUse
                    if (post) bands else 0,            // postEqBandCount
                    withEnh                            // limiterInUse
                ).build()

                val inUse = if (post) cfg.isPostEqInUse else cfg.isPreEqInUse
                val gotB = if (post) cfg.postEqBandCount else cfg.preEqBandCount
                if (!inUse || gotB != bands) {
                    lastErrIn("构造回读不符 %s=%s inUse=%s"
                        .format(if (post) "postEqBandCount" else "preEqBandCount", gotB, inUse))
                    return@runCatching null
                }
                if (withEnh && (!cfg.isMbcInUse || cfg.mbcBandCount != mbcCount || !cfg.isLimiterInUse)) {
                    lastErrIn("构造回读不符 mbc/limiter")
                    return@runCatching null
                }

                val e = DynamicsProcessing(0, id, cfg)
                e.enabled = true
                val after = e.config
                val aInUse = if (post) after.isPostEqInUse else after.isPreEqInUse
                val aGot = if (post) after.postEqBandCount else after.preEqBandCount
                if (!aInUse || aGot != bands) {
                    lastErrIn("启用后回读不符 %s=%s inUse=%s"
                        .format(if (post) "postEqBandCount" else "preEqBandCount", aGot, aInUse))
                    runCatching { e.release() }
                    return@runCatching null
                }
                if (withEnh && (!after.isMbcInUse || after.mbcBandCount != mbcCount || !after.isLimiterInUse)) {
                    lastErrIn("启用后回读不符 mbc/limiter")
                    runCatching { e.release() }
                    return@runCatching null
                }
                // 分频点必须设备真收得下：写一遍再读回截止频率
                if (withEnh && cut != null) {
                    val probe = DynamicsProcessing.Mbc(true, true, mbcCount)
                    probe.setBand(0, DynamicsProcessing.MbcBand(
                        true, cut[0], 20f, 200f, 1f, -12f, 3f, -90f, 1f, 0f, 0f))
                    probe.setBand(1, DynamicsProcessing.MbcBand(
                        true, cut[1], 20f, 200f, 1f, -12f, 3f, -90f, 1f, 0f, 0f))
                    probe.setBand(2, DynamicsProcessing.MbcBand(
                        true, cut[2], 20f, 200f, 1f, -12f, 3f, -90f, 1f, 0f, 0f))
                    e.setMbcAllChannelsTo(probe)
                    val back = e.config.getMbcBandByChannelIndex(0, 2).cutoffFrequency
                    if (abs(back - cut[2]) > cut[2] * 0.25f + 1f) {
                        lastErrIn("分频点回读不符 期望${cut[2]} 实得$back")
                        runCatching { e.release() }
                        return@runCatching null
                    }
                }

                usePost = post
                freqs = table
                mbcOn = withEnh && cut != null
                limiterOn = withEnh && cut != null
                mbcCutoffs = cut ?: FloatArray(0)
                selfCheck = "${if (post) "PostEq" else "PreEq"} ${bands} 段｜构造与启用后均回读确认" +
                        if (mbcOn) "｜Mbc+Limiter 已回读确认" else ""
                styleSelfCheck = if (mbcOn) "待写入参数后回读" else "本机未接受多带压缩/限幅，仅 EQ 生效"
                e
            }.onFailure { lastErrIn(it.message ?: it.javaClass.simpleName) }.getOrNull()

            if (d != null) return d
        }
        return null
    }

    fun release() {
        runCatching { dp?.release() }
        dp = null
        freqs = FloatArray(0)
        sessionId = 0
        usePost = false
        mbcOn = false
        limiterOn = false
        mbcCutoffs = FloatArray(0)
        selfCheck = "未初始化"
        styleSelfCheck = "未初始化"
    }

    fun apply(p: Profile) {
        val d = dp
        if (d == null) return
        val n = freqs.size
        runCatching {
            val eq = DynamicsProcessing.Eq(true, true, n)
            for (i in 0 until n) {
                eq.setBand(i, DynamicsProcessing.EqBand(true, freqs[i], p.gains.getOrElse(i) { 0f }))
            }
            if (usePost) d.setPostEqAllChannelsTo(eq) else d.setPreEqAllChannelsTo(eq)
        }.onFailure {
            selfCheck = "写入 EQ 失败：" + (it.message ?: it.javaClass.simpleName)
            return@apply
        }
        // 回读校验：拿一段非零增益比回来，证明系统真的接受了
        runCatching {
            val probe = (0 until n).firstOrNull { p.gains.getOrElse(it) { 0f } != 0f } ?: 0
            val want = p.gains.getOrElse(probe) { 0f }
            val got = if (usePost) d.getPostEqBandByChannelIndex(0, probe).gain
            else d.getPreEqBandByChannelIndex(0, probe).gain
            selfCheck = "${if (usePost) "PostEq" else "PreEq"} ${n} 段｜回读 b$probe 期望%+.1f 实得%+.1f"
                .format(want, got) + if (abs(got - want) < 0.5f) " ✓" else " ✗未生效"
        }.onFailure {
            selfCheck = "回读失败：" + (it.message ?: it.javaClass.simpleName)
        }
        applyStyle(d)
    }

    /** 写入当前处理组合，并回读一个带阈值来证明设备真的收下了 */
    private fun applyStyle(d: DynamicsProcessing) {
        if (!mbcOn || mbcCutoffs.size < 3) return
        val st = STYLES[Prefs.soundStyle] ?: STYLES.getValue("关闭")
        val wantTh = st.high.threshold
        runCatching {
            val on = !st.off
            val mbc = DynamicsProcessing.Mbc(on, true, 3)
            mbc.setBand(0, mb(mbcCutoffs[0], st.low, on))
            mbc.setBand(1, mb(mbcCutoffs[1], st.mid, on))
            mbc.setBand(2, mb(mbcCutoffs[2], st.high, on))
            d.setMbcAllChannelsTo(mbc)
            if (limiterOn) {
                d.setLimiterAllChannelsTo(DynamicsProcessing.Limiter(
                    on, true, 0, st.limAttack, st.limRelease,
                    st.limRatio, st.limThreshold, st.limPostGain))
            }
        }.onFailure {
            styleSelfCheck = "写入组合失败：" + (it.message ?: it.javaClass.simpleName)
            return
        }
        runCatching {
            val back = d.config.getMbcBandByChannelIndex(0, 2).threshold
            val limBack = if (limiterOn) d.config.getLimiterByChannelIndex(0).threshold else back
            val tag = Prefs.soundStyle
            styleSelfCheck = "$tag｜高频带阈值回读 期望%+.1f 实得%+.1f".format(wantTh, back) +
                    if (abs(back - wantTh) < 1.5f) " ✓" else " ✗未生效" +
                            "｜限幅回读 %+.1f".format(limBack)
        }.onFailure {
            styleSelfCheck = "组合回读失败：" + (it.message ?: it.javaClass.simpleName)
        }
    }

    private fun mb(cut: Float, s: BandSpec, on: Boolean) = DynamicsProcessing.MbcBand(
        on, cut, s.attack, s.release, s.ratio, s.threshold, s.knee,
        s.gate, s.expRatio, s.preGain, s.postGain)

    /** 切换处理组合：立刻生效并重新回读 */
    fun setStyle(name: String) {
        if (!styleNames.contains(name)) return
        Prefs.soundStyle = name
        apply(current())
    }

    // ---------------- 预设 ----------------

    private val CURVES: Map<String, Array<FloatArray>> = mapOf(
        "原声" to arrayOf(f(20f, 0f), f(100f, 0f), f(1000f, 0f), f(8000f, 0f), f(16000f, 0f)),
        "人声增强" to arrayOf(f(60f, -2f), f(200f, 1f), f(800f, 4f), f(2500f, 4f), f(6000f, 1f), f(14000f, -1f)),
        "低音强化" to arrayOf(f(40f, 8f), f(100f, 6f), f(300f, 1f), f(1500f, -1f), f(6000f, -3f), f(15000f, -3f)),
        "古典" to arrayOf(f(60f, 3f), f(250f, 1f), f(1000f, 0f), f(4000f, 2f), f(12000f, 3f)),
        "播客" to arrayOf(f(80f, -6f), f(300f, -1f), f(1200f, 5f), f(3500f, 3f), f(10000f, -4f)),
        "摇滚" to arrayOf(f(60f, 5f), f(250f, -1f), f(1000f, 1f), f(4000f, 4f), f(12000f, 3f)),
        "夜听" to arrayOf(f(60f, -2f), f(300f, 2f), f(1200f, 3f), f(4000f, 0f), f(12000f, -4f)),
        "现场" to arrayOf(f(50f, 4f), f(200f, 2f), f(800f, 0f), f(3000f, 2f), f(9000f, 3f), f(16000f, 2f)),
        // HIFI：公开报道的 Harman 2019 入耳目标（105Hz 以下约 +6.4dB 低架、
        // 2.5kHz 以上约 -1.4dB 高架）。按中心频率取样，属工程近似。
        "HIFI" to arrayOf(f(31.5f, 6.4f), f(63f, 6.0f), f(125f, 3.2f), f(250f, 1.0f),
            f(500f, 0.0f), f(1000f, 0.0f), f(2000f, 0.2f), f(4000f, 0.0f),
            f(8000f, -0.6f), f(16000f, -1.4f)),
        // v1.8.3 新增。数值参考公开母带/混音 cheat sheet 的频段职责，
        // 统一把单段增益限制在 ±5dB 内：15 段叠加容易推爆尾部限幅，也会把底噪一起抬起来。
        // 金属：低频有力 + 250~500Hz 挖浊 + 3k/5k 攻击感，8k 以上只轻抬防镲片刺耳
        "金属" to arrayOf(f(25f, -1f), f(80f, 4f), f(250f, -3f), f(500f, -3f),
            f(3000f, 4f), f(5000f, 5f), f(8000f, 1f), f(12000f, 2f), f(16000f, -1f)),
        // 后摇：给 250~800Hz 让位换取音墙层次，12k/16k 空气感
        "后摇" to arrayOf(f(25f, -1f), f(80f, 2f), f(250f, -1.5f), f(800f, -1f),
            f(2500f, 1f), f(6000f, 2f), f(12000f, 3.5f), f(16000f, 3f)),
        // 影视OST：sub 与低频体感（院线混音常在 30Hz 以下被削），中高频保留对白清晰度
        "影视OST" to arrayOf(f(25f, 4f), f(60f, 3f), f(200f, -1.5f), f(500f, -1f),
            f(2000f, 1.5f), f(6000f, 2f), f(14000f, 3f)),
        // 大编制：40~125Hz 厅堂感，250~800Hz 让位避免声部拥挤，8k 以上提亮不靠 4~6k
        "大编制" to arrayOf(f(40f, 2.5f), f(125f, 1f), f(400f, -1f), f(1200f, 0f),
            f(3500f, 1.5f), f(8000f, 2f), f(15000f, 2.5f)),
        // ASMR：60~125Hz 收近讲轰鸣，2~4k 增摩擦质感（不超 3dB 防刺耳），6~8k 削齿音，12k+ 收毛刺
        "ASMR" to arrayOf(f(60f, -2.5f), f(125f, -1f), f(400f, 0.5f), f(1000f, 1f),
            f(3000f, 2.5f), f(5000f, 2f), f(7500f, -2f), f(12000f, -1.5f), f(16000f, -3f))
    )

    // 必须与 CURVES 键一致，否则界面上"加了但看不见"
    val presetNames: List<String>
        get() = listOf("原声", "人声增强", "低音强化", "古典", "播客", "摇滚", "夜听", "现场", "HIFI",
            "金属", "后摇", "影视OST", "大编制", "ASMR")

    private fun f(hz: Float, db: Float) = floatArrayOf(hz, db)

    private fun curveToBands(curve: Array<FloatArray>): FloatArray {
        val n = freqs.size
        if (n == 0) return FloatArray(0)
        return (0 until n).map { i -> interp(curve, freqs[i]).coerceIn(GAIN_LO, GAIN_HI) }.toFloatArray()
    }

    private fun interp(curve: Array<FloatArray>, hz: Float): Float {
        if (curve.isEmpty()) return 0f
        if (hz <= curve.first()[0]) return curve.first()[1]
        if (hz >= curve.last()[0]) return curve.last()[1]
        for (i in 0 until curve.size - 1) {
            val a = curve[i]; val bb = curve[i + 1]
            if (hz >= a[0] && hz <= bb[0]) {
                val span = ln(bb[0]) - ln(a[0])
                val t = if (span <= 0.0) 0f else ((ln(hz) - ln(a[0])) / span).toFloat()
                return a[1] + (bb[1] - a[1]) * t
            }
        }
        return 0f
    }

    fun build(name: String, gains: FloatArray, bass: Int, surround: Int) =
        Profile(name, gains, bass, surround)

    fun preset(name: String): Profile =
        Profile(name, curveToBands(CURVES[name] ?: CURVES.getValue("原声")), 0, 0)

    fun current(): Profile {
        val n = Prefs.soundActive
        custom().firstOrNull { it.name == n }?.let { return it }
        return preset(n)
    }

    fun custom(): List<Profile> {
        val raw = Prefs.soundCustom
        if (raw.isBlank()) return emptyList()
        val out = mutableListOf<Profile>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val g = o.optJSONArray("g") ?: continue
                val gains = FloatArray(g.length()) { k -> g.optDouble(k, 0.0).toFloat() }
                out += Profile(o.optString("n"), gains, o.optInt("b"), o.optInt("v"))
            }
        }
        return out
    }

    private fun encode(list: List<Profile>) {
        val arr = JSONArray()
        list.forEach { q ->
            val o = JSONObject(); o.put("n", q.name)
            o.put("g", JSONArray(q.gains.toList())); o.put("b", q.bass); o.put("v", q.surround)
            arr.put(o)
        }
        Prefs.soundCustom = arr.toString()
    }

    fun save(ctx: Context, p: Profile): Boolean {
        if (p.name.isBlank() || p.name.length > 24) return false
        if (presetNames.contains(p.name)) return false
        encode(custom().filterNot { it.name == p.name } + p)
        Prefs.soundActive = p.name
        apply(p)
        return true
    }

    fun delete(name: String) {
        encode(custom().filterNot { it.name == name })
        if (Prefs.soundActive == name) select("原声")
    }

    fun select(name: String) {
        Prefs.soundActive = name
        apply(current())
    }

    /** 供界面重新跑一次自检（改完档位想看回读结果时用） */
    fun recheck() {
        if (dp == null && sessionId != 0) dp = openDp(sessionId)
        apply(current())
    }
}
