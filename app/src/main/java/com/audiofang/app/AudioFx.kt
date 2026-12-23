package com.audiofang.app

import android.content.Context
import android.media.audiofx.BassBoost
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.EnvironmentalReverb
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
 * 应用内音效链。
 *
 * v1.5.8 两处实质修正：
 *
 * 1) 频段单位。Equalizer.getBandFreqRange 返回的是**毫赫(mHz)**，上一版当成 Hz 用，
 *    于是界面显示 60.0k / 234.9k 这种不可能的频率，更严重的是预设曲线按这些值插值，
 *    全部落到超声段，等于每段都取曲线末端增益 —— 用户听到"没效果"就是这个原因。
 *    现在统一除以 1000 换算成 Hz。
 *
 * 2) 频段数。系统 Equalizer 在这台机器上只有 5 段，且段数由厂商决定，问不出来更多。
 *    所以优先用 DynamicsProcessing 的 PreEq 自建 15 段（中心频率我们定），
 *    创建失败或 ROM 不支持时退回 Equalizer，并把**当前生效的引擎**显示到界面上，
 *    便于确认真正走的是哪条路径。
 *
 * 空间感：Virtualizer 在很多设备上几乎听不出来（OpenSL 的 3D 音效实现质量参差），
 * 所以改成 Virtualizer + EnvironmentalReverb 一起驱动 —— 混响才是真正能被耳朵听见的
 * "空间感"，Android 的 EnvironmentalReverb 由系统软件实现，可用性远高于 Virtualizer。
 *
 * 所有效果只作用于本应用播放，不改动已导出的音频文件。
 */
object AudioFx {
    private const val TAG = "AudioFx"

    /** DP 分支用固定的 15 段中心频率（Hz） */
    private val DP_FREQS = floatArrayOf(
        25f, 40f, 63f, 100f, 160f, 250f, 400f, 630f,
        1000f, 1600f, 2500f, 4000f, 6300f, 10000f, 16000f
    )
    private const val DP_GAIN_RANGE = 24f

    data class Profile(
        val name: String,
        val gains: FloatArray,
        val bass: Int,
        val surround: Int
    )

    private var dp: DynamicsProcessing? = null
    private var eqLegacy: Equalizer? = null
    private var bassFx: BassBoost? = null
    private var virtFx: Virtualizer? = null
    private var reverbFx: EnvironmentalReverb? = null
    private var sessionId = 0

    /** 当前生效引擎的说明，直接显示在界面上 */
    var engineLabel: String = "未初始化"
        private set

    private val eqEnabled get() = dp != null || eqLegacy != null

    fun supported(): Boolean = eqEnabled

    fun bandCount(): Int = when {
        dp != null -> DP_FREQS.size
        eqLegacy != null -> runCatching { eqLegacy!!.numberOfBands.toInt() }.getOrDefault(0)
        else -> 0
    }

    /** 频段中心频率标签，全部以 Hz 为单位显示（已修正 mHz）。 */
    fun bandLabels(): List<String> {
        if (dp != null) return DP_FREQS.map { hzLabel(it) }
        val e = eqLegacy ?: return emptyList()
        return (0 until bandCount()).map { i ->
            val r = runCatching { e.getBandFreqRange(i.toShort()) }.getOrNull()
            if (r == null || r.size < 2) "?"
            else {
                // getBandFreqRange 单位是毫赫
                val lo = max(r[0], 1) / 1000f
                val hi = max(r[1], 1) / 1000f
                hzLabel(sqrt(lo * hi))
            }
        }
    }

    private fun hzLabel(hz: Float): String =
        if (hz >= 1000f) String.format("%.1fk", hz / 1000f) else hz.toInt().toString()

    fun levelRangeDb(): Pair<Float, Float> {
        dp?.let { return -DP_GAIN_RANGE to DP_GAIN_RANGE }
        val e = eqLegacy ?: return -15f to 15f
        val r = runCatching { e.bandLevelRange }.getOrNull() ?: return -15f to 15f
        return r[0] / 100f to r[1] / 100f
    }

    fun attach(id: Int) {
        if (id == 0) return
        if (id == sessionId && eqEnabled) { apply(current()); return }
        release()
        sessionId = id
        dp = openDp(id)
        if (dp == null) {
            eqLegacy = runCatching { Equalizer(0, id).apply { enabled = true } }
                .onFailure { Log.w(TAG, "Equalizer unavailable: ${it.message}") }.getOrNull()
        }
        engineLabel = if (dp != null) "DynamicsProcessing 预均衡 ${DP_FREQS.size} 段"
        else if (eqLegacy != null) "系统均衡器 ${bandCount()} 段"
        else "本机无可用的均衡器实现"
        bassFx = runCatching { BassBoost(0, id).apply { enabled = true } }
            .onFailure { Log.w(TAG, "BassBoost unavailable: ${it.message}") }.getOrNull()
        virtFx = runCatching { Virtualizer(0, id).apply { enabled = true } }
            .onFailure { Log.w(TAG, "Virtualizer unavailable: ${it.message}") }.getOrNull()
        reverbFx = runCatching { EnvironmentalReverb(0, id).apply { enabled = true } }
            .onFailure { Log.w(TAG, "Reverb unavailable: ${it.message}") }.getOrNull()
        apply(current())
    }

    private fun openDp(id: Int): DynamicsProcessing? = runCatching {
        val cfg = DynamicsProcessing.Config.Builder(
            // 常量在 DynamicsProcessing 类上（不在 Config），只有两个取值：
            // 均衡器是频域整形，取频率分辨率优先
            DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
            2, false,
            2, true, DP_FREQS.size,
            false, 0,
            false
        ).build()
        val d = DynamicsProcessing(0, id, cfg)
        d.enabled = true
        d
    }.onFailure {
        Log.w(TAG, "DynamicsProcessing unavailable: ${it.message}")
        runCatching { dp?.release() }
        dp = null
    }.getOrNull()

    fun release() {
        runCatching { dp?.release() }; dp = null
        runCatching { eqLegacy?.release() }; eqLegacy = null
        runCatching { bassFx?.release() }; bassFx = null
        runCatching { virtFx?.release() }; virtFx = null
        runCatching { reverbFx?.release() }; reverbFx = null
        sessionId = 0
        engineLabel = "未初始化"
    }

    fun apply(p: Profile) {
        val d = dp
        if (d != null) {
            val n = DP_FREQS.size
            runCatching {
                val eq = DynamicsProcessing.Eq(true, true, n)
                for (i in 0 until n) {
                    eq.setBand(i, DynamicsProcessing.EqBand(true, DP_FREQS[i], p.gains.getOrElse(i) { 0f }))
                }
                d.setPreEqAllChannelsTo(eq)
            }.onFailure { Log.w(TAG, "DP eq apply failed: ${it.message}") }
        } else {
            val e = eqLegacy
            if (e != null) {
                val n = bandCount()
                for (i in 0 until min(n, p.gains.size)) {
                    runCatching { e.setBandLevel(i.toShort(), (p.gains[i] * 100).toInt().toShort()) }
                }
            }
        }
        runCatching { bassFx?.setStrength(p.bass.toShort()) }
        applySpace(p.surround)
    }

    /**
     * 空间感 = Virtualizer + 混响一起推。
     * surround 0..1000，按 OpenSL 取值范围映射：
     * roomLevel / reverbLevel 单位毫贝(mB)，衰减时间单位毫秒，延迟单位毫秒。
     */
    private fun applySpace(surround: Int) {
        val s = surround.coerceIn(0, 1000)
        runCatching { virtFx?.setStrength(s.toShort()) }
        val rv = reverbFx ?: return
        runCatching {
            if (s == 0) { rv.enabled = false; return }
            rv.enabled = true
            rv.setRoomLevel((-1000 + s / 4).toShort())        // 房间本体衰减
            rv.setRoomHFLevel((-800 + s / 6).toShort())        // 高频衰减更少，听起来更"敞"
            rv.setDecayTime(1200 + s * 4)                      // 1.2s ~ 5.2s
            rv.setDecayHFRatio((700 + s / 4).toShort())
            rv.setReflectionsLevel((-1200 + s / 3).toShort())
            rv.setReflectionsDelay((20 + s / 40).toInt())
            rv.setReverbLevel((-600 + s / 3).toShort())        // 后期混响抬升，空间感主力
            rv.setReverbDelay((40 + s / 50).toInt())
            rv.setDiffusion((12000 - s / 2).toShort())
            rv.setDensity((8000 - s / 2).toShort())
        }.onFailure { Log.w(TAG, "reverb apply failed: ${it.message}") }
    }

    // ---------------- 预设与自定义 ----------------

    /** 频点曲线：(Hz, dB)，按 log2 插值。 */
    private val CURVES: Map<String, Array<FloatArray>> = mapOf(
        "原声" to arrayOf(f(20f, 0f), f(100f, 0f), f(1000f, 0f), f(8000f, 0f), f(16000f, 0f)),
        "人声增强" to arrayOf(f(60f, -2f), f(200f, 1f), f(800f, 4f), f(2500f, 4f), f(6000f, 1f), f(14000f, -1f)),
        "低音强化" to arrayOf(f(40f, 7f), f(100f, 5f), f(300f, 1f), f(1500f, -1f), f(6000f, -2f), f(15000f, -2f)),
        "古典" to arrayOf(f(60f, 2f), f(250f, 1f), f(1000f, 0f), f(4000f, 2f), f(12000f, 2f)),
        "播客" to arrayOf(f(80f, -4f), f(300f, -1f), f(1200f, 4f), f(3500f, 3f), f(10000f, -3f)),
        "摇滚" to arrayOf(f(60f, 4f), f(250f, -1f), f(1000f, 1f), f(4000f, 3f), f(12000f, 3f)),
        "夜听" to arrayOf(f(60f, -2f), f(300f, 2f), f(1200f, 3f), f(4000f, 0f), f(12000f, -4f)),
        "现场" to arrayOf(f(50f, 3f), f(200f, 2f), f(800f, 0f), f(3000f, 2f), f(9000f, 3f), f(16000f, 2f))
    )

    val presetNames: List<String>
        get() = listOf("原声", "人声增强", "低音强化", "古典", "播客", "摇滚", "夜听", "现场")

    private fun f(hz: Float, db: Float) = floatArrayOf(hz, db)

    private fun curveToBands(curve: Array<FloatArray>): FloatArray {
        val n = bandCount()
        if (n <= 0) return FloatArray(0)
        val (lo, hi) = levelRangeDb()
        return (0 until n).map { i ->
            val center = if (dp != null) DP_FREQS[i] else {
                val e = eqLegacy
                val r = e?.runCatching { getBandFreqRange(i.toShort()) }?.getOrNull()
                if (r != null && r.size >= 2) sqrt(max(r[0], 1) * max(r[1], 1) / 1_000_000.0).toFloat()
                else 1000f * 2f.pow((i - (n - 1) / 2f).toFloat())
            }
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
