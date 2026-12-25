package com.audiofang.app

import android.os.Bundle
import kotlin.math.abs
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * 音效设置页：预设 + 逐段增益 + 低音/环绕 + 自定义命名保存。
 *
 * 界面用代码搭（与 renderTasks、PlayerPage 行视图同一套做法），不新增只在此页出现的布局 id。
 * 频段数量与电平范围都问系统均衡器要，不在代码里写死 10 段——厂商实现可能是 5 段或 15 段。
 */
class SoundActivity : AppCompatActivity() {

    private lateinit var col: LinearLayout
    private lateinit var status: TextView
    private lateinit var bandsBox: LinearLayout
    private lateinit var presetsBox: LinearLayout
    private lateinit var styleBox: LinearLayout
    private lateinit var cfStatus: TextView
    private val fieldSeeks = ArrayList<SeekBar>()
    private val fieldLabels = ArrayList<TextView>()
    private lateinit var stepBox: LinearLayout
    private lateinit var customBox: LinearLayout
    // 精调步长：滑杆在手机上很难停在想要的小数上，给 ± 按钮做步进
    private var stepDb = 0.5f
    private var bandBars = ArrayList<SeekBar>()
    private var bandValueLabels = ArrayList<TextView>()

    private val d get() = resources.displayMetrics.density

    companion object {
        /** 滑杆档位上限：(24-(-24)) / 0.1 = 480，即一格 0.1dB */
        private const val SEEK_MAX = 480
    }
    private fun dp(v: Int) = (v * d).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)

        val scroll = android.widget.ScrollView(this)
        col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        col.addView(text("音效设置", 22f, true))
        col.addView(text(
            "只影响本应用播放时的听感，不会修改已导出的音频文件；文件本身仍是无损抽出的原轨。",
            12f, false, top = 6, bottom = 12))
        status = text("正在初始化系统均衡器……", 12f, false, bottom = 8)
        col.addView(status)

        col.addView(text("预设（可左右滑动查看全部）", 14f, true, top = 12, bottom = 6))
        // 9 个预设一行放不下，之前用的是普通横向 LinearLayout，        // 超出宽度直接裁掉且无法滚动，用户看到的就是"预设少了几个"
        presetsBox = rowContainer(wrap = true)
        col.addView(android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(presetsBox)
        })

        col.addView(text("处理组合（一键切换，与上面 EQ 叠加）", 14f, true, top = 12, bottom = 6))
        styleBox = rowContainer(wrap = true)
        col.addView(android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(styleBox)
        })
        col.addView(text(
            "组合走系统多带压缩 + 限幅：低频带压轰鸣、中频带做均衡、高频带抑制齿音。" +
            "分频点由本机接受的范围决定，下方自检行会写明是否真的生效。",
            11f, false, bottom = 4))

        col.addView(text("声场与净化", 16f, true, top = 14, bottom = 2))
        cfStatus = text("生效状态：待确认", 12f, false, bottom = 6)
        col.addView(cfStatus)

        soundField("高通滤波", 0, Crossfeed.HPF_MAX,
            "切掉次声、空调嗡嗡与近讲喷麦。",
            "冲突：与「低音强化 / 影视OST / 金属」的低频提升互相抵消（先切后抬抬不回来）；也与处理组合的低频带压缩目标重叠，二选一即可。",
            { p ->
                val hz = if (p < Crossfeed.HPF_MIN) 0 else p.coerceAtMost(Crossfeed.HPF_MAX)
                Crossfeed.hpfHz = hz
                Prefs.crossfeedHpf = hz
                hzText(hz)
            })
        soundField("立体声宽度", 1, Crossfeed.WIDTH_MAX - Crossfeed.WIDTH_MIN,
            "调左右声道的差值：>100% 更开阔，<100% 向中间聚拢（50% 接近单声道）。",
            "冲突：与交叉馈送方向相反（一个推远一个拉近），同时拉大等于互相抵消；展宽会抬高高频差值，让组合里的齿音带更容易触发；假头部 ASMR 建议保持 100%，展宽会把录好的方位信息按比例夸大。",
            { p ->
                val w = (p + Crossfeed.WIDTH_MIN).coerceIn(Crossfeed.WIDTH_MIN, Crossfeed.WIDTH_MAX)
                Crossfeed.width = w
                Prefs.crossfeedWidth = w
                w.toString() + "%"
            })
        soundField("交叉馈送", 2, Crossfeed.MAX,
            "把对侧声道经低通+全通+约 0.55ms 延迟后小比例馈入本侧，让声像从颅内移到头外，接近音箱听感。",
            "冲突：会收窄立体声，与上面的宽度反向；强度 0 时逐样本原样透传。代价：为挂这些处理已放弃 offload 播放，后台功耗略增。",
            { p ->
                Crossfeed.level = p.coerceIn(0, Crossfeed.MAX)
                Prefs.crossfeed = Crossfeed.level
                ((Crossfeed.mixRatio() * 100).toInt()).toString() + "%"
            })
        soundField("左右平衡", 3, Crossfeed.BAL_MAX * 2,
            "把声像整体往左/右移，偏离侧最多降到 10%，中心侧保持原电平。",
            "冲突：会破坏双耳（假头部）素材的原始定位，ASMR 建议保持居中；与交叉馈送叠加时偏移更明显。居中时严格等于不处理（没用等功率 pan，避免整体凭空掉 3dB）。",
            { p ->
                val b = (p - Crossfeed.BAL_MAX).coerceIn(-Crossfeed.BAL_MAX, Crossfeed.BAL_MAX)
                Crossfeed.balance = b
                Prefs.crossfeedBalance = b
                balText(b)
            })
        col.addView(text(
            "四者在同一个音频处理器内完成，顺序固定为高通→宽度→交叉馈送→平衡。" +
            "数值实验确认宽度与交叉馈送可交换、平衡不可，所以平衡必须排最后。",
            11f, false, bottom = 4))

        col.addView(text("频段增益", 14f, true, top = 12, bottom = 4))
        col.addView(text("精调步长", 12f, true, bottom = 2))
        stepBox = rowContainer(wrap = true)
        col.addView(stepBox)
        bandsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(bandsBox)


        // v1.6.6 按要求移除空间感可调项：不再提供该滑杆，强度恒为 0
        // （crossfeed 逐样本旁路），其余 EQ 项保持不变
        val acts = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(14), 0, 0)
        }
        acts.addView(actionButton("保存为自定义", 0f) { saveAs() })
        acts.addView(actionButton("恢复原声", 8f) { AudioFx.select("原声"); render() })
        acts.addView(actionButton("全部归零", 8f) { zeroBands() })
        acts.addView(actionButton("自检", 8f) { AudioFx.recheck(); render() })
        col.addView(acts)

        col.addView(text("已保存的自定义档位（长按可重命名/删除，可左右滑动）", 14f, true, top = 16, bottom = 6))
        customBox = rowContainer(wrap = true)
        col.addView(android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(customBox)
        })

        scroll.addView(col)
        setContentView(scroll)
        render()
    }

    override fun onResume() {
        super.onResume()
        // 服务创建时 AudioTrack 可能还不存在，导致 DP 没挂上；进页面补一次再渲染
        AudioFx.recheck()
        Crossfeed.applyFromPrefs()
        render()
    }

    // ---------------- 渲染 ----------------

    private fun render() {
        val n = AudioFx.bandCount()
        if (!AudioFx.supported() || n == 0) {
            status.text = "本机无可用的均衡器实现（${AudioFx.engineLabel}），音效不会生效。"
            bandsBox.removeAllViews()
            bandBars.clear()
            bandValueLabels.clear()
        } else {
            val (lo, hi) = AudioFx.levelRangeDb()
            status.text = "${AudioFx.engineLabel}｜每段 ${lo.toInt()}dB ~ +${hi.toInt()}dB｜当前「${Prefs.soundActive}」\n" +
                "自检：${AudioFx.selfCheck}\n${AudioFx.styleLabel()}｜${AudioFx.styleSelfCheck}"
            ensureBands()
            syncBandValues()
        }
        renderPresets()
        renderStyles()
        renderSteps()
        renderSoundFields()
        renderCustom()
        val cur = AudioFx.current()
    }

    private fun ensureBands() {
        val n = AudioFx.bandCount()
        if (bandBars.size == n) return
        bandBars = ArrayList()
        bandValueLabels = ArrayList()
        bandsBox.removeAllViews()
        val labels = AudioFx.bandLabels()
        for (i in 0 until n) {
            val line = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            line.addView(text(labels.getOrElse(i) { "?" }, 12f, false, width = dp(48)))
            val bar = makeSeek(SEEK_MAX) { applyEdits() }
            bandBars += bar
            line.addView(bar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val valTxt = text("0dB", 12f, false, width = dp(50))
            (valTxt.layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(4)
            bandValueLabels += valTxt
            line.addView(valTxt)
            // 先 − 再 +，点一下立刻见效，不用先把滑杆拖过头再回拉
            line.addView(stepButton("−", 4) { nudgeBand(i, -stepDb) })
            line.addView(stepButton("+", 2) { nudgeBand(i, stepDb) })
            bandsBox.addView(line)
        }
    }

    private fun syncBandValues() {
        val (lo, hi) = AudioFx.levelRangeDb()
        val cur = AudioFx.current()
        bandBars.forEachIndexed { i, bar ->
            val g = cur.gains.getOrElse(i) { 0f }
            bar.progress = pctOf(g, lo, hi)
            bandValueLabels.getOrNull(i)?.text = fmtDb(g)
        }
    }

    private fun renderPresets() {
        presetsBox.removeAllViews()
        AudioFx.presetNames.forEach { name ->
            val on = name == Prefs.soundActive
            presetsBox.addView(chip(name, on) { AudioFx.select(name); render() })
        }
    }

    private fun renderStyles() {
        styleBox.removeAllViews()
        if (!AudioFx.enhancedSupported()) {
            styleBox.addView(text("本机未接受多带压缩/限幅，组合暂不可用", 12f, false))
            return
        }
        val cur = Prefs.soundStyle
        AudioFx.styleNames.forEach { name ->
            styleBox.addView(chip(name, name == cur, name.length > 6) {
                AudioFx.setStyle(name); render()
            })
        }
    }

    private fun renderSteps() {
        stepBox.removeAllViews()
        listOf(0.1f, 0.5f, 1f).forEach { v ->
            val label = if (v < 1f) String.format("%.1f dB", v) else "1.0 dB"
            stepBox.addView(chip(label, abs(stepDb - v) < 0.001f, true) {
                stepDb = v; renderSteps()
            })
        }
    }

    /** 按精调步长增减某一段，并同步滑杆与数值标签 */
    private fun nudgeBand(i: Int, delta: Float) {
        val bar = bandBars.getOrNull(i) ?: return
        val (lo, hi) = AudioFx.levelRangeDb()
        val cur = gainOf(bar.progress, lo, hi) + delta
        val clamped = cur.coerceIn(lo, hi)
        bar.progress = pctOf(clamped, lo, hi)
        applyEdits()
    }

    /** 渲染交叉馈送的滑杆、步长 chip 与生效状态 */
    private fun hzText(hz: Int): String = if (hz <= 0) "关" else hz.toString() + "Hz"

    private fun balText(b: Int): String =
        if (b == 0) "居中" else if (b > 0) "右 +" + b else "左 +" + (-b)

    /**
     * 声场控件统一模板：标题行（标题 + 数值）/ 滑杆行（− 滑杆 +）/ 作用说明 / 冲突说明。
     * 四行结构完全一致，页面才整齐；idx 与信号链顺序一致，nudge 靠它找回对应滑杆。
     */
    private fun soundField(
        title: String,
        idx: Int,
        seekMax: Int,
        what: String,
        conflict: String,
        onSet: (Int) -> String
    ) {
        val valTxt = text("", 12f, false, width = dp(58))
        fieldLabels.add(valTxt)
        val seek = SeekBar(this).apply {
            max = seekMax
            setPadding(0, dp(6), 0, dp(6))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    valTxt.text = onSet(p)
                }

                override fun onStartTrackingTouch(bar: SeekBar?) = Unit
                override fun onStopTrackingTouch(bar: SeekBar?) {
                    Crossfeed.resetStats()
                    refreshFieldStatus()
                }
            })
        }
        fieldSeeks.add(seek)

        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        head.addView(text(title, 13f, true))
        head.addView(valTxt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            .apply { marginStart = dp(8) })
        col.addView(head)

        val line = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        line.addView(stepButton("−", 4) { nudgeField(idx, -1) })
        line.addView(seek, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        line.addView(stepButton("+", 4) { nudgeField(idx, 1) })
        col.addView(line)

        col.addView(text(what, 11f, false))
        col.addView(text(conflict, 11f, false, bottom = 4))
    }

    /**
     * 加减按钮精调：各自步长按物理意义定——高通 10Hz（再细耳朵分不出）、
     * 宽度 5%、交叉馈送 5%、平衡 5。
     */
    private fun nudgeField(idx: Int, dir: Int) {
        val seek = fieldSeeks.getOrNull(idx) ?: return
        val label = fieldLabels.getOrNull(idx) ?: return
        val step = when (idx) {
            0 -> 10
            1 -> 5
            2 -> 50
            else -> 5
        }
        val p = (seek.progress + dir * step).coerceIn(0, seek.max)
        seek.progress = p
        label.text = when (idx) {
            0 -> {
                val hz = if (p < Crossfeed.HPF_MIN) 0 else p
                Crossfeed.hpfHz = hz
                Prefs.crossfeedHpf = hz
                hzText(hz)
            }
            1 -> {
                val w = (p + Crossfeed.WIDTH_MIN).coerceIn(Crossfeed.WIDTH_MIN, Crossfeed.WIDTH_MAX)
                Crossfeed.width = w
                Prefs.crossfeedWidth = w
                w.toString() + "%"
            }
            2 -> {
                Crossfeed.level = p.coerceIn(0, Crossfeed.MAX)
                Prefs.crossfeed = Crossfeed.level
                ((Crossfeed.mixRatio() * 100).toInt()).toString() + "%"
            }
            else -> {
                val b = (p - Crossfeed.BAL_MAX).coerceIn(-Crossfeed.BAL_MAX, Crossfeed.BAL_MAX)
                Crossfeed.balance = b
                Prefs.crossfeedBalance = b
                balText(b)
            }
        }
        Crossfeed.resetStats()
        refreshFieldStatus()
    }

    /** 回填四个滑杆与数值，顺序与信号链一致；滑杆范围决定偏移量 */
    private fun renderSoundFields() {
        Crossfeed.applyFromPrefs()
        if (fieldSeeks.size < 4) return
        val vals = intArrayOf(
            Crossfeed.hpfHz.coerceIn(0, Crossfeed.HPF_MAX),
            (Crossfeed.width - Crossfeed.WIDTH_MIN)
                .coerceIn(0, Crossfeed.WIDTH_MAX - Crossfeed.WIDTH_MIN),
            Crossfeed.level.coerceIn(0, Crossfeed.MAX),
            (Crossfeed.balance + Crossfeed.BAL_MAX).coerceIn(0, Crossfeed.BAL_MAX * 2)
        )
        val texts = arrayOf(
            hzText(Crossfeed.hpfHz),
            Crossfeed.width.toString() + "%",
            ((Crossfeed.mixRatio() * 100).toInt()).toString() + "%",
            balText(Crossfeed.balance)
        )
        for (i in 0 until 4) {
            fieldSeeks[i].progress = vals[i]
            fieldLabels[i].text = texts[i]
        }
        refreshFieldStatus()
    }

    private fun refreshFieldStatus() {
        cfStatus.text = "生效状态：" + Crossfeed.status()
    }

    private fun renderCustom() {
        customBox.removeAllViews()
        val list = AudioFx.custom()
        if (list.isEmpty()) {
            customBox.addView(text("还没有保存过自定义档位。调好滑杆后点「保存为自定义」。", 12f, false))
            return
        }
        list.forEach { p ->
            val on = p.name == Prefs.soundActive
            customBox.addView(chip(p.name, on, p.name.length > 6) {
                AudioFx.select(p.name); render()
            }.apply {
                setOnLongClickListener { askRenameOrDelete(p.name); true }
            })
        }
    }

    // ---------------- 交互 ----------------

    private fun applyEdits() {
        val p = collect()
        AudioFx.apply(p)
        bandValueLabels.forEachIndexed { i, tv -> tv.text = fmtDb(p.gains.getOrElse(i) { 0f }) }
    }

    private fun zeroBands() {
        bandBars.forEach { it.progress = pctOf(0f, AudioFx.levelRangeDb().first, AudioFx.levelRangeDb().second) }
        applyEdits()
    }

    private fun collect(): AudioFx.Profile {
        val (lo, hi) = AudioFx.levelRangeDb()
        val gains = FloatArray(bandBars.size) { i -> gainOf(bandBars[i].progress, lo, hi) }
        return AudioFx.build(Prefs.soundActive, gains, 0, 0)
    }

    // 480 档覆盖 -24~+24dB，正好一格 0.1dB；原来的 200 档一格是 0.24dB，
    // 手指永远停不到 +3.0，只能停在 +2.88 —— 这是加 +/- 按钮必须一并解决的根因
    private fun pctOf(db: Float, lo: Float, hi: Float): Int =
        (((db - lo) / (hi - lo) * SEEK_MAX).toInt()).coerceIn(0, SEEK_MAX)

    private fun gainOf(pct: Int, lo: Float, hi: Float): Float = lo + (hi - lo) * pct / SEEK_MAX

    private fun fmtDb(g: Float): String = (if (g > 0) "+" else "") + String.format("%.1f", g) + "dB"

    private fun saveAs() {
        if (!AudioFx.supported()) {
            Toast.makeText(this, "本机不支持系统均衡器，无法保存", Toast.LENGTH_LONG).show()
            return
        }
        val p = collect()
        val box = EditText(this).apply {
            hint = "给这套音效起个名字（不超过 24 字）"
            setText("自定义 " + (AudioFx.custom().size + 1))
            maxLines = 1
            UiTheme.input(this)
        }
        AlertDialog.Builder(this)
            .setTitle("保存自定义档位")
            .setView(wrapPadding(box))
            .setPositiveButton("保存") { _, _ ->
                val name = box.text.toString().trim()
                when {
                    name.isBlank() -> Toast.makeText(this, "名字不能为空", Toast.LENGTH_SHORT).show()
                    AudioFx.presetNames.contains(name) ->
                        Toast.makeText(this, "这个名字和预设重名，换一个", Toast.LENGTH_SHORT).show()
                    !AudioFx.save(this, p.copy(name = name)) ->
                        Toast.makeText(this, "保存失败：名字为空或过长", Toast.LENGTH_SHORT).show()
                    else -> {
                        Toast.makeText(this, "已保存「$name」并启用", Toast.LENGTH_SHORT).show()
                        render()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun askRenameOrDelete(name: String) {
        AlertDialog.Builder(this)
            .setTitle(name)
            .setItems(arrayOf("重命名", "删除")) { _, which ->
                if (which == 0) rename(name) else { AudioFx.delete(name); render() }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun rename(old: String) {
        val box = EditText(this).apply { setText(old); maxLines = 1; UiTheme.input(this) }
        AlertDialog.Builder(this)
            .setTitle("重命名")
            .setView(wrapPadding(box))
            .setPositiveButton("确定") { _, _ ->
                val t = box.text.toString().trim()
                val p = AudioFx.custom().firstOrNull { it.name == old }
                if (t.isBlank() || p == null) return@setPositiveButton
                if (AudioFx.presetNames.contains(t)) {
                    Toast.makeText(this, "这个名字和预设重名", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val wasActive = Prefs.soundActive == old
                AudioFx.delete(old)
                AudioFx.save(this, p.copy(name = t))
                if (!wasActive) AudioFx.select(Prefs.soundActive)
                render()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------- 小控件 ----------------

    private fun text(
        content: String, size: Float, bold: Boolean,
        width: Int = 0, top: Int = 0, bottom: Int = 0
    ): TextView = TextView(this).apply {
        text = content
        textSize = size
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        UiTheme.body(this)
        if (width > 0) layoutParams = LinearLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        if (top > 0 || bottom > 0) setPadding(0, dp(top), 0, dp(bottom))
    }

    private fun rowContainer(wrap: Boolean) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        if (!wrap) {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun makeSeek(max: Int, onChange: () -> Unit): SeekBar = SeekBar(this).apply {
        this.max = max
        setPadding(0, dp(6), 0, dp(6))
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, p: Int, fromUser: Boolean) = Unit
            override fun onStartTrackingTouch(bar: SeekBar?) = Unit
            override fun onStopTrackingTouch(bar: SeekBar?) = onChange()
        })
    }

    /** 紧凑的 −/+ 精调按钮，比 chip 更窄，保证一行放得下 */
    private fun stepButton(label: String, hPadDp: Int, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 13f
            isAllCaps = false
            minWidth = 0
            minHeight = 0
            setPadding(dp(hPadDp), 0, dp(hPadDp), 0)
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(34)).apply { marginStart = dp(2) }
            UiTheme.roundButton(this)
            setOnClickListener { onClick() }
        }

    private fun chip(label: String, selected: Boolean, wideText: Boolean = false, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = if (wideText) 11f else 12f
            isAllCaps = false
            minWidth = 0
            setPadding(dp(12), 0, dp(12), 0)
            UiTheme.roundButton(this)
            setTextColor(ContextCompat.getColor(
                context, if (selected) R.color.af_brand else R.color.af_text_body))
            setTypeface(null, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            setOnClickListener { onClick() }
        }

    private fun actionButton(label: String, startDp: Float, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 12f
            isAllCaps = false
            UiTheme.roundButton(this)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (startDp > 0) marginStart = dp(startDp.toInt())
            }
            setOnClickListener { onClick() }
        }

    private fun wrapPadding(v: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(8), dp(20), 0)
        addView(v)
    }
}
