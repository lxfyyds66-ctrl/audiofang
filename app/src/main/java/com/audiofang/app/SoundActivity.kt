package com.audiofang.app

import android.os.Bundle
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
    private lateinit var customBox: LinearLayout
    private lateinit var surroundBar: SeekBar
    private var bandBars = ArrayList<SeekBar>()
    private var bandValueLabels = ArrayList<TextView>()

    private val d get() = resources.displayMetrics.density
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

        col.addView(text("频段增益", 14f, true, top = 12, bottom = 4))
        bandsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(bandsBox)

        col.addView(text("空间感（双耳渲染，无混响拖尾）", 14f, true, top = 12, bottom = 2))
        surroundBar = makeSeek(1000) { applyEdits() }
        col.addView(surroundBar)
        col.addView(text("拉高即增强头外声像，0 为完全旁通（信号按字节原样输出）。", 12f, false, top = 2))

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
            status.text = "${AudioFx.engineLabel}｜每段 ${lo.toInt()}dB ~ +${hi.toInt()}dB｜当前「${Prefs.soundActive}」\n自检：${AudioFx.selfCheck}"
            ensureBands()
            syncBandValues()
        }
        renderPresets()
        renderCustom()
        val cur = AudioFx.current()
        surroundBar.progress = cur.surround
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
            val bar = makeSeek(200) { applyEdits() }
            bandBars += bar
            line.addView(bar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val valTxt = text("0dB", 12f, false, width = dp(52))
            (valTxt.layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(6)
            bandValueLabels += valTxt
            line.addView(valTxt)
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
        surroundBar.progress = 0
        applyEdits()
    }

    private fun collect(): AudioFx.Profile {
        val (lo, hi) = AudioFx.levelRangeDb()
        val gains = FloatArray(bandBars.size) { i -> gainOf(bandBars[i].progress, lo, hi) }
        return AudioFx.build(Prefs.soundActive, gains, 0, surroundBar.progress)
    }

    private fun pctOf(db: Float, lo: Float, hi: Float): Int =
        (((db - lo) / (hi - lo) * 200f).toInt()).coerceIn(0, 200)

    private fun gainOf(pct: Int, lo: Float, hi: Float): Float = lo + (hi - lo) * pct / 200f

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
