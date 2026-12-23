package com.audiofang.app

import android.content.Context
import android.media.audiofx.DynamicsProcessing
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 音效：均衡器走 DynamicsProcessing（API 28+，本工程 minSdk 29），空间感走软件 crossfeed。
 *
 * v1.6.2 的两个关键改变（都是被前几轮的误判逼出来的）：
 *
 * 1) 不再手写双二阶，按用户要求换成系统 DynamicsProcessing 的 PreEq 阶段。
 *
 * 2) 加"自检回读"，因为上一版我误判过一次：`Config.Builder` 那个 9 参构造在
 *    Android 官方文档与 .NET/Xamarin 映射里的参数名不一致（前者第 5 位是 useEq，
 *    后者第 3 位是 preEqInUse），而我只传了构造参数、又把增益写进 PreEq，
 *    结果"创建成功但没进架构"，我还错怪成厂商实现假生效。
 *    现在改成：先用 Builder 起个壳，再用**参数含义唯一的 Channel 构造**
 *    `Channel(inputGain, preEqInUse, preEqBandCount, mbcInUse, mbcBandCount,
 *              postEqInUse, postEqBandCount, limiterInUse)`
 *    显式声明架构，写完增益后**回读** band 的 gain 与段数，把结论显示在界面上。
 *    生效与否从此由设备自证，不再靠"没抛异常"推断。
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

    private const val GAIN_LO = -24f
    private const val GAIN_HI = 24f

    data class Profile(
        val name: String,
        val gains: FloatArray,
        val bass: Int,          // 已停用，仅为兼容旧存档
        val surround: Int
    )

    private var dp: DynamicsProcessing? = null
    private var freqs: FloatArray = FloatArray(0)
    private var sessionId = 0

    /** 设备实际把 EQ 放在哪个 stage：由回读决定，不猜 */
    private var usePost = false

    /** 自检结论，直接显示在界面上；不要再用"没报错"当生效证据 */
    var selfCheck: String = "未初始化"
        private set

    val engineLabel: String
        get() = if (dp == null) "DynamicsProcessing 不可用（$selfCheck）"
        else "DynamicsProcessing ${if (usePost) "PostEq" else "PreEq"} ${freqs.size} 段｜$selfCheck"

    fun supported(): Boolean = dp != null
    fun bandCount(): Int = freqs.size
    fun levelRangeDb(): Pair<Float, Float> = GAIN_LO to GAIN_HI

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
     * 打开设备可用的 EQ。
     *
     * 两套文档对 Config.Builder 那 9 个位置参数的命名并不一致（Android 侧写作
     * useInputFader/useEq，.NET 绑定同一位置写作 preEqInUse/mbcInUse），
     * v1.6.2 就是被这个歧义坑了：Builder 与 Channel 双写段数，设备校验直接报
     * "PreEqBandCount changed from 2 to 5"，结果 EQ 整个不可用。
     *
     * 现在不再依赖位置参数语义：构造时把所有 stage 关掉，改用 Builder 上
     * 语义唯一的 setPreEqAllChannelsTo / setPostEqAllChannelsTo 来声明架构，
     * 并且 PRE、POST 两种 stage × 15/10/5 段逐一尝试，**每次都用回读校验**，
     * 只有 config 回读确认段数吻合才算成功。这样无论厂商怎么解释参数，
     * 生效与否都由设备自己回答，不是我推断。
     */
    /**
     * 打开设备接受的 EQ 架构。
     *
     * Config.Builder 的九个位置参数描述符是 IIZIZIZIZ，两轮真机报错把它的确切含义钉死了：
     *   v1.6.2 传 (variant, 2, false, 2, true, N, false, 0, false) → 报
     *          "PreEqBandCount changed from 2 to 5"
     *   v1.6.3 传 (variant, 2, false, 2, false, 0, false, 0, false) → 报
     *          "PostEqBandCount changed from 0 to 5"
     * 即第 2 位是 channelCount，第 3/4 位是 preEqInUse/preEqBandCount，
     * 第 5/6 位是 mbcInUse/mbcBandCount，第 7/8 位是 postEqInUse/postEqBandCount，
     * 第 9 位是 limiterInUse。段数**必须在构造时就声明对**，之后再改会被拒。
     *
     * 因此这里直接在构造里声明目标 stage 与段数，不再叠加 Channel（避免二次声明冲突），
     * 并保留 config 回读校验：PreEq、PostEq 各按 15/10/5 段试探，只认回读结果。
     */
    private fun openDp(id: Int): DynamicsProcessing? {
        var lastErr = ""
        for (post in listOf(false, true)) {
            for ((bands, table) in CANDIDATES) {
                val d = runCatching {
                    val cfg = DynamicsProcessing.Config.Builder(
                        DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                        2,                        // channelCount
                        if (post) false else true,   // preEqInUse
                        if (post) 0 else bands,      // preEqBandCount
                        false, 0,                    // mbcInUse / mbcBandCount
                        if (post) true else false,   // postEqInUse
                        if (post) bands else 0,      // postEqBandCount
                        false                        // limiterInUse
                    ).build()

                    val inUse = if (post) cfg.isPostEqInUse else cfg.isPreEqInUse
                    val got = if (post) cfg.postEqBandCount else cfg.preEqBandCount
                    if (!inUse || got != bands) {
                        lastErr = "构造回读不符 %s=%s inUse=%s".format(
                            if (post) "postEqBandCount" else "preEqBandCount", got, inUse)
                        return@runCatching null
                    }
                    val e = DynamicsProcessing(0, id, cfg)
                    e.enabled = true
                    val after = e.config
                    val aInUse = if (post) after.isPostEqInUse else after.isPreEqInUse
                    val aGot = if (post) after.postEqBandCount else after.preEqBandCount
                    if (!aInUse || aGot != bands) {
                        lastErr = "启用后回读不符 %s=%s inUse=%s".format(
                            if (post) "postEqBandCount" else "preEqBandCount", aGot, aInUse)
                        runCatching { e.release() }
                        return@runCatching null
                    }
                    usePost = post
                    freqs = table
                    selfCheck = "${if (post) "PostEq" else "PreEq"} ${bands} 段｜构造与启用后均回读确认"
                    e
                }.onFailure { lastErr = it.message ?: it.javaClass.simpleName }.getOrNull()
                if (d != null) return d
            }
        }
        selfCheck = "设备未接受任何 EQ 架构（" + lastErr + "）"
        return null
    }

    fun release() {
        runCatching { dp?.release() }
        dp = null
        freqs = FloatArray(0)
        sessionId = 0
        usePost = false
        selfCheck = "未初始化"
        Binaural.level = 0
    }

    fun apply(p: Profile) {
        val d = dp
        if (d == null) {
            Binaural.level = 0  // v1.6.6 已移除空间感可调项，恒为旁路（处理器与仿真保留）
            return
        }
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
                    .format(want, got) +
                    if (kotlin.math.abs(got - want) < 0.5f) " ✓" else " ✗未生效"
        }.onFailure {
            selfCheck = "回读失败：" + (it.message ?: it.javaClass.simpleName)
        }
        Binaural.level = 0  // v1.6.6 已移除空间感可调项，恒为旁路（处理器与仿真保留）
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
            f(8000f, -0.6f), f(16000f, -1.4f))
    )

    // 必须与 CURVES 键一致，否则界面上"加了但看不见"
    val presetNames: List<String>
        get() = listOf("原声", "人声增强", "低音强化", "古典", "播客", "摇滚", "夜听", "现场", "HIFI")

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
            val a = curve[i]; val b = curve[i + 1]
            if (hz >= a[0] && hz <= b[0]) {
                val span = ln(b[0]) - ln(a[0])
                val t = if (span <= 0.0) 0f else ((ln(hz) - ln(a[0])) / span).toFloat()
                return a[1] + (b[1] - a[1]) * t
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
