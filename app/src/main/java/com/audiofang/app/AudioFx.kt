package com.audiofang.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 音效总控。
 *
 * v1.6.1 起全部走自研软件处理链：
 * - 均衡器 = [EqAudioProcessor]（10 段 RBJ peaking，中心频率与增益范围由本类定义）
 * - 空间感 = [BinauralAudioProcessor]（crossfeed 双耳渲染）
 *
 * 不再使用 DynamicsProcessing / Equalizer / BassBoost / Virtualizer：
 * v1.6.0 实测这些厂商实现会"构造成功但毫无作用"，界面还显示"已生效"，属于最难排查的一类问题。
 *
 * 所有效果只作用于本应用播放时的听感，不会修改已导出的音频文件。
 */
object AudioFx {

    /** 可调增益范围（dB）。软件实现，不必迁就厂商给的 bandLevelRange。 */
    private const val GAIN_LO = -12f
    private const val GAIN_HI = 12f

    data class Profile(
        val name: String,
        val gains: FloatArray,
        val bass: Int,          // 已停用，仅为兼容旧存档保留
        val surround: Int
    )

    val engineLabel: String = "软件参量均衡器 ${Eq.FREQS.size} 段 + 双耳渲染"

    fun supported(): Boolean = true
    fun bandCount(): Int = Eq.FREQS.size

    fun bandLabels(): List<String> = Eq.FREQS.map { hz ->
        if (hz >= 1000f) String.format("%.1fk", hz / 1000f) else hz.toString().removeSuffix(".0")
    }

    fun levelRangeDb(): Pair<Float, Float> = GAIN_LO to GAIN_HI

    /** 保留旧签名：软件链不需要 audioSessionId，这里只负责把当前档位推进去。 */
    fun attach(@Suppress("UNUSED_PARAMETER") sessionId: Int) {
        apply(current())
    }

    fun release() {
        Eq.update(FloatArray(Eq.FREQS.size))
        Binaural.level = 0
    }

    fun apply(p: Profile) {
        Eq.update(p.gains)
        Binaural.level = p.surround.coerceIn(0, 1000)
    }

    // ---------------- 预设 ----------------

    /** 频点曲线：(Hz, dB)，按 log2 插值到 10 段中心频率。 */
    private val CURVES: Map<String, Array<FloatArray>> = mapOf(
        "原声" to arrayOf(f(20f, 0f), f(100f, 0f), f(1000f, 0f), f(8000f, 0f), f(16000f, 0f)),
        "人声增强" to arrayOf(f(60f, -2f), f(200f, 1f), f(800f, 4f), f(2500f, 4f), f(6000f, 1f), f(14000f, -1f)),
        "低音强化" to arrayOf(f(40f, 7f), f(100f, 5f), f(300f, 1f), f(1500f, -1f), f(6000f, -2f), f(15000f, -2f)),
        "古典" to arrayOf(f(60f, 2f), f(250f, 1f), f(1000f, 0f), f(4000f, 2f), f(12000f, 2f)),
        "播客" to arrayOf(f(80f, -4f), f(300f, -1f), f(1200f, 4f), f(3500f, 3f), f(10000f, -3f)),
        "摇滚" to arrayOf(f(60f, 4f), f(250f, -1f), f(1000f, 1f), f(4000f, 3f), f(12000f, 3f)),
        "夜听" to arrayOf(f(60f, -2f), f(300f, 2f), f(1200f, 3f), f(4000f, 0f), f(12000f, -4f)),
        "现场" to arrayOf(f(50f, 3f), f(200f, 2f), f(800f, 0f), f(3000f, 2f), f(9000f, 3f), f(16000f, 2f)),
        // HIFI：按公开报道的 Harman 2019 入耳目标参数（105Hz 以下 +6.4dB 低架、
        // 2.5kHz 以上 -1.4dB 高架）在 10 段中心频率上取样。
        // 仿真实测合成响应：40Hz +8.2dB、105Hz +6.1dB、1kHz +0.2dB、16kHz -1.5dB。
        // 属工程近似，不是厂商公布的逐点数据。
        "HIFI" to arrayOf(f(31.5f, 6.4f), f(63f, 6.0f), f(125f, 3.2f), f(250f, 1.0f),
            f(500f, 0.0f), f(1000f, 0.0f), f(2000f, 0.2f), f(4000f, 0.0f),
            f(8000f, -0.6f), f(16000f, -1.4f))
    )

    // 这个列表必须与 CURVES 的键完全一致：v1.6.0 就是 HIFI 写进了 CURVES 却没进这里，
    // 界面上按 presetNames 渲染，结果"加了但看不见"。测试已钉住两者一致。
    val presetNames: List<String>
        get() = listOf("原声", "人声增强", "低音强化", "古典", "播客", "摇滚", "夜听", "现场", "HIFI")

    private fun f(hz: Float, db: Float) = floatArrayOf(hz, db)

    private fun curveToBands(curve: Array<FloatArray>): FloatArray {
        val n = Eq.FREQS.size
        return (0 until n).map { i ->
            interp(curve, Eq.FREQS[i]).coerceIn(GAIN_LO, GAIN_HI)
        }.toFloatArray()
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
}
