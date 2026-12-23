package com.audiofang.app

import android.content.Context
import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.media.audiofx.Virtualizer
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 应用内音效（EQ + 低音增强 + 环绕）。
 *
 * 三件必须说清楚的事：
 * 1) 走系统 android.media.audiofx，挂在 ExoPlayer 的 audioSessionId 上，因此
 *    **只影响本 App 播放时的听感，不会改动已经导出的音频文件**——文件本身仍是无损抽取的原轨。
 * 2) 均衡器由厂商实现，频段数与电平范围是设备给的，不是我们定的；
 *    有的 ROM 返回 5 段、有的 15 段、个别定制 ROM 直接不支持。所以全部调用都包 runCatching，
 *    不支持时界面给出说明而不是崩溃或假装生效。
 * 3) 预设按「频点曲线」定义，再按设备实际频段中心频率插值，
 *    这样同一套预设在不同频段数上表现一致。
 */
object AudioFx {
    private const val TAG = "AudioFx"

    data class Profile(
        val name: String,
        val gains: FloatArray,   // 每段增益，单位 dB
        val bass: Int,           // 0..1000
        val surround: Int        // 0..1000
    )

    private var eq: Equalizer? = null
    private var bassFx: BassBoost? = null
    private var virtFx: Virtualizer? = null
    private var sessionId = 0

    /** 频点曲线：(Hz, dB)，按 log2 插值。 */
    private val CURVES: Map<String, Array<FloatArray>> = mapOf(
        "原声" to arrayOf(f(20f, 0f), f(100f, 0f), f(1000f, 0f), f(8000f, 0f), f(16000f, 0f)),
        "人声增强" to arrayOf(f(60f, -2f), f(200f, 1f), f(800f, 4f), f(2500f, 4f), f(6000f, 1f), f(14000f, -1f)),
        "低音强化" to arrayOf(f(40f, 7f), f(100f, 5f), f(300f, 1f), f(1500f, -1f), f(6000f, -2f), f(15000f, -2f)),
        "古典" to arrayOf(f(60f, 2f), f(250f, 1f), f(1000f, 0f), f(4000f, 2f), f(12000f, 2f)),
        "播客" to arrayOf(f(80f, -4f), f(300f, -1f), f(1200f, 4f), f(3500f, 3f), f(10000f, -3f)),
        "摇滚" to arrayOf(f(60f, 4f), f(250f, -1f), f(1000f, 1f), f(4000f, 3f), f(12000f, 3f)),
        "夜听" to arrayOf(f(60f, -2f), f(300f, 2f), f(1200f, 3f), f(4000f, 0f), f(12000f, -4f))
    )

    val presetNames: List<String> get() = listOf("原声", "人声增强", "低音强化", "古典", "播客", "摇滚", "夜听")

    private fun f(hz: Float, db: Float) = floatArrayOf(hz, db)

    fun supported(): Boolean = eq != null

    fun bandCount(): Int = eq?.runCatching { numberOfBands.toInt() }?.getOrNull() ?: 0

    /** 各频段中心频率（kHz 文本），用于界面标注。 */
    fun bandLabels(): List<String> {
        val e = eq ?: return emptyList()
        return (0 until bandCount()).map { i ->
            val r = runCatching { e.getBandFreqRange(i.toShort()) }.getOrNull() ?: return@map "?"
            val center = sqrt(max(r[0], 1) * max(r[1], 1).toDouble())
            val hz = center.toFloat()
            if (hz >= 1000) String.format("%.1fk", hz / 1000) else hz.toInt().toString()
        }
    }

    fun levelRangeDb(): Pair<Float, Float> {
        val r = eq?.runCatching { bandLevelRange }?.getOrNull() ?: return -15f to 15f
        return r[0] / 100f to r[1] / 100f
    }

    /** 把曲线按设备频段采样成每段 dB 增益。 */
    private fun curveToBands(curve: Array<FloatArray>): FloatArray {
        val n = bandCount()
        if (n <= 0) return FloatArray(0)
        val (lo, hi) = levelRangeDb()
        return (0 until n).map { i ->
            val r = runCatching { eq!!.getBandFreqRange(i.toShort()) }.getOrNull()
            val center = if (r != null) sqrt(max(r[0], 1) * max(r[1], 1).toDouble()).toFloat()
            else 1000f * 2f.pow((i - (n - 1) / 2f).toFloat())
            interp(curve, center).coerceIn(lo, hi)
        }.toFloatArray()
    }

    private fun interp(curve: Array<FloatArray>, hz: Float): Float {
        if (curve.isEmpty()) return 0f
        if (hz <= curve.first()[0]) return curve.first()[1]
        if (hz >= curve.last()[0]) return curve.last()[1]
        for (i in 0 until curve.size - 1) {
            val a = curve[i]; val b = curve[i + 1]
            if (hz in a[0]..b[0]) {
                val t = ((ln(hz) - ln(a[0])) / (ln(b[0]) - ln(a[0]))).toFloat()
                return a[1] + (b[1] - a[1]) * t
            }
        }
        return 0f
    }

    /** 服务创建播放器后调用；重复调用同一 session 会被忽略。 */
    fun attach(id: Int) {
        if (id == 0) return
        if (id == sessionId && eq != null) { apply(current()); return }
        release()
        sessionId = id
        eq = runCatching { Equalizer(0, id).apply { enabled = true } }
            .onFailure { Log.w(TAG, "Equalizer unavailable: ${it.message}") }.getOrNull()
        bassFx = runCatching { BassBoost(0, id).apply { enabled = true } }
            .onFailure { Log.w(TAG, "BassBoost unavailable: ${it.message}") }.getOrNull()
        virtFx = runCatching { Virtualizer(0, id).apply { enabled = true } }
            .onFailure { Log.w(TAG, "Virtualizer unavailable: ${it.message}") }.getOrNull()
        apply(current())
    }

    fun release() {
        runCatching { eq?.release() }; eq = null
        runCatching { bassFx?.release() }; bassFx = null
        runCatching { virtFx?.release() }; virtFx = null
        sessionId = 0
    }

    fun apply(p: Profile) {
        val e = eq
        if (e != null) {
            val n = bandCount()
            for (i in 0 until min(n, p.gains.size)) {
                runCatching { e.setBandLevel(i.toShort(), (p.gains[i] * 100).toInt().toShort()) }
            }
        }
        runCatching { bassFx?.setStrength(p.bass.toShort()) }
        runCatching { virtFx?.setStrength(p.surround.toShort()) }
    }

    fun build(name: String, gains: FloatArray, bass: Int, surround: Int) =
        Profile(name, gains, bass, surround)

    fun preset(name: String): Profile =
        Profile(name, curveToBands(CURVES[name] ?: CURVES.getValue("原声")), 0, 0)

    /** 当前生效档位：先查自定义，再查预设。 */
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

    /** 保存或覆盖同名自定义档位；返回是否写入成功。 */
    fun save(ctx: Context, p: Profile): Boolean {
        if (p.name.isBlank() || p.name.length > 24) return false
        if (presetNames.contains(p.name)) return false
        val list = custom().filterNot { it.name == p.name } + p
        val arr = JSONArray()
        list.forEach { q ->
            val o = JSONObject()
            o.put("n", q.name)
            o.put("g", JSONArray(q.gains.toList()))
            o.put("b", q.bass)
            o.put("v", q.surround)
            arr.put(o)
        }
        Prefs.soundCustom = arr.toString()
        Prefs.soundActive = p.name
        apply(p)
        return true
    }

    fun delete(name: String) {
        val list = custom().filterNot { it.name == name }
        val arr = JSONArray()
        list.forEach { q ->
            val o = JSONObject(); o.put("n", q.name)
            o.put("g", JSONArray(q.gains.toList())); o.put("b", q.bass); o.put("v", q.surround)
            arr.put(o)
        }
        Prefs.soundCustom = arr.toString()
        if (Prefs.soundActive == name) select("原声")
    }

    fun select(name: String) {
        Prefs.soundActive = name
        apply(current())
    }
}
