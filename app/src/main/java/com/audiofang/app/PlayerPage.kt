package com.audiofang.app

import android.content.ComponentName
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 播放页：列表 + 筛选标签 + 底部播放条。
 *
 * 从 MainActivity 里剥出来单独成类，是因为主类已经背着一堆平台分流逻辑，
 * 再把 MediaController 的连接、轮询、删除确认塞进去会彻底读不动。
 *
 * 关键点：这里只是控制器，真正在播的是 [AudioPlayerService] 里的 ExoPlayer。
 * 所以退出播放页、甚至退出 App 界面，只要服务还在，声音就不会断——
 * release() 只断开控制端连接，不会停止播放。
 */
class PlayerPage(
    private val activity: AppCompatActivity,
    private val root: View
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())

    private val list: RecyclerView = root.findViewById(R.id.audioList)
    private val filterRow: LinearLayout = root.findViewById(R.id.filterRow)
    private val nowPlaying: TextView = root.findViewById(R.id.nowPlaying)
    private val timeText: TextView = root.findViewById(R.id.timeText)
    private val seek: SeekBar = root.findViewById(R.id.seek)
    private val btnPlayPause: ImageButton = root.findViewById(R.id.btnPlayPause)
    private val btnPrev: ImageButton = root.findViewById(R.id.btnPrev)
    private val btnNext: ImageButton = root.findViewById(R.id.btnNext)

    private var controller: MediaController? = null
    private var connecting = false
    private var pendingPlay: Int = -1

    private var all: List<AudioLibrary.AudioItem> = emptyList()
    private var shown: List<AudioLibrary.AudioItem> = emptyList()
    private var filter = AudioLibrary.ALL
    private var loading = false

    private val adapter = RowAdapter()

    init {
        // 不设 LayoutManager 的 RecyclerView 是「静默空白」——不报错也不显示，最容易漏
        list.layoutManager = LinearLayoutManager(activity)
        list.adapter = adapter
        buildChips()
        btnPlayPause.setOnClickListener { toggle() }
        btnPrev.setOnClickListener { withController { it.seekToPrevious() } }
        btnNext.setOnClickListener { withController { it.seekToNext() } }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) timeText.text =
                        AudioLibrary.clockText(progress.toLong()) + " / " +
                        AudioLibrary.clockText(controller?.duration ?: 0L)
            }

            override fun onStartTrackingTouch(sb: SeekBar?) = Unit

            override fun onStopTrackingTouch(sb: SeekBar?) {
                val pos = (sb?.progress ?: 0).toLong()
                withController { it.seekTo(pos) }
            }
        })
    }

    /** 页面切到前台时调用：连控制器、拉列表、起进度轮询。 */
    fun onShown() {
        ensureConnected()
        reload()
        handler.post(tick)
    }

    /** 页面切走：停轮询省 CPU，控制器保持连接（音乐继续放）。 */
    fun onHidden() {
        handler.removeCallbacks(tick)
    }

    fun onDestroy() {
        handler.removeCallbacks(tick)
        scope.cancel()
        controller?.removeListener(playerListener)
        controller?.release()
        controller = null
    }

    // ---------------- 控制器连接 ----------------

    private fun ensureConnected() {
        if (controller != null || connecting) return
        connecting = true
        val f = try {
            // SessionToken 解析失败是同步抛的，不包起来就是一次闪退
            val token = SessionToken(activity, ComponentName(activity, AudioPlayerService::class.java))
            MediaController.Builder(activity, token).buildAsync()
        } catch (e: Exception) {
            connecting = false
            Toast.makeText(activity,
                "播放服务不可用：" + (e.message ?: e.javaClass.simpleName), Toast.LENGTH_LONG).show()
            return
        }
        f.addListener({
            connecting = false
            try {
                controller = f.get().apply { addListener(playerListener) }
            } catch (e: Exception) {
                Toast.makeText(activity, "连不上播放服务：" + (e.message ?: ""), Toast.LENGTH_SHORT).show()
                return@addListener
            }
            syncFromPlayer()
            val wait = pendingPlay
            pendingPlay = -1
            if (wait >= 0) startPlayback(wait)
        }, ContextCompat.getMainExecutor(activity))
    }

    /** 控制器还没连上时先发起连接并提示，不假装操作成功。 */
    private fun withController(block: (MediaController) -> Unit) {
        val c = controller
        if (c == null) {
            ensureConnected()
            Toast.makeText(activity, "正在连接播放服务，请再点一次", Toast.LENGTH_SHORT).show()
            return
        }
        block(c)
    }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) = syncFromPlayer()
        override fun onMediaItemTransition(item: MediaItem?, reason: Int) = syncFromPlayer()
        override fun onEvents(player: Player, events: Player.Events) = syncFromPlayer()
    }

    private fun syncFromPlayer() {
        val c = controller ?: return
        btnPlayPause.setImageResource(if (c.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        val idx = c.currentMediaItemIndex
        val item = c.currentMediaItem
        nowPlaying.text = when {
            item == null -> "未选择音频"
            idx in shown.indices -> shown[idx].title
            else -> item.mediaMetadata.title?.toString() ?: item.mediaId
        }
        val d = c.duration
        if (d > 0) seek.max = d.toInt() else seek.max = 0
    }

    private val tick = object : Runnable {
        override fun run() {
            val c = controller
            if (c != null && c.duration > 0) {
                seek.progress = c.currentPosition.toInt()
                timeText.text = AudioLibrary.clockText(c.currentPosition) + " / " +
                        AudioLibrary.clockText(c.duration)
            }
            handler.postDelayed(this, 500)
        }
    }

    // ---------------- 列表 ----------------

    private fun reload() {
        if (loading) return
        loading = true
        render()
        scope.launch {
            val data = withContext(Dispatchers.IO) { AudioLibrary.list(activity) }
            all = data
            loading = false
            render()
        }
    }

    private fun render() {
        shown = if (filter == AudioLibrary.ALL) all else all.filter { it.platform == filter }
        adapter.notifyDataSetChanged()
    }

    private fun buildChips() {
        filterRow.removeAllViews()
        val specs = listOf(
            AudioLibrary.ALL to "全部",
            AudioLibrary.BILI to "B站",
            AudioLibrary.DOUYIN to "抖音",
            AudioLibrary.YOUTUBE to "油管",
            AudioLibrary.EXTRACT to "本地提取"
        )
        for ((key, label) in specs) {
            val b = Button(activity).apply {
                text = label
                textSize = 12f
                minWidth = 0
                isAllCaps = false
                minimumWidth = 0
                setPadding(18, 0, 18, 0)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = 6 }
                UiTheme.roundButton(this)
                setOnClickListener { filter = key; render() }
            }
            chipStyle(b, key == filter)
            filterRow.addView(b)
        }
    }

    private fun chipStyle(b: Button, selected: Boolean) {
        val active = ContextCompat.getColor(activity, R.color.af_brand)
        val idle = ContextCompat.getColor(activity, R.color.af_text_secondary)
        b.setTextColor(if (selected) active else idle)
        b.setTypeface(null, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
    }

    // ---------------- 播放与删除 ----------------

    private fun playAt(index: Int) {
        if (index !in shown.indices) return
        if (controller == null) {
            pendingPlay = index
            ensureConnected()
            Toast.makeText(activity, "正在启动播放服务……", Toast.LENGTH_SHORT).show()
            return
        }
        startPlayback(index)
    }

    private fun startPlayback(index: Int) {
        val c = controller ?: return
        if (shown.isEmpty()) return
        c.setMediaItems(shown.map { it.toMediaItem() })
        c.seekTo(index, 0L)
        c.play()
        syncFromPlayer()
    }

    private fun toggle() {
        val c = controller ?: run { ensureConnected(); return }
        if (c.isPlaying) {
            c.pause()
        } else if (c.mediaItemCount == 0) {
            if (shown.isEmpty()) reload() else playAt(0)
        } else {
            c.play()
        }
        btnPlayPause.setImageResource(if (c.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
    }

    private fun confirmDelete(item: AudioLibrary.AudioItem) {
        AlertDialog.Builder(activity)
            .setTitle("删除音频")
            .setMessage("将删除文件「" + item.title + "」，删除后不可恢复（任务记录不受影响）。")
            .setPositiveButton("删除") { _, _ -> doDelete(item) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun doDelete(item: AudioLibrary.AudioItem) {
        scope.launch {
            val ok = withContext(Dispatchers.IO) { AudioLibrary.delete(activity, item) }
            if (!ok) {
                Toast.makeText(activity, "删除失败：文件可能已被移走", Toast.LENGTH_SHORT).show()
            } else {
                val c = controller
                if (c != null && c.currentMediaItem?.mediaId == item.id.toString()) {
                    c.pause()
                }
                all = all.filterNot { it.id == item.id }
                render()
                Toast.makeText(activity, "已删除", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun AudioLibrary.AudioItem.toMediaItem(): MediaItem =
        MediaItem.Builder()
            .setMediaId(id.toString())
            .setUri(uri)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(title).build())
            .build()

    // ---------------- 行视图 ----------------

    private inner class RowAdapter : RecyclerView.Adapter<RowVH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowVH {
            val d = activity.resources.displayMetrics.density
            val row = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, (12 * d).toInt(), 0, (12 * d).toInt())
            }
            val texts = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val title = TextView(parent.context).apply {
                textSize = 14f
                maxLines = 2
                UiTheme.body(this)
            }
            val meta = TextView(parent.context).apply {
                textSize = 12f
                setPadding(0, 4, 0, 0)
                UiTheme.caption(this)
            }
            texts.addView(title)
            texts.addView(meta)
            val del = ImageButton(parent.context).apply {
                setContentDescription("删除该音频")
                setImageResource(R.drawable.ic_delete)
                setBackgroundResource(android.R.color.transparent)
                scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                setPadding((12 * d).toInt(), (8 * d).toInt(), 0, (8 * d).toInt())
            }
            row.addView(texts)
            row.addView(del)
            return RowVH(row, title, meta, del)
        }

        override fun getItemCount(): Int = shown.size

        override fun onBindViewHolder(h: RowVH, position: Int) {
            val item = shown[position]
            h.title.text = item.title
            h.meta.text = AudioLibrary.platformLabel(item.platform) + " · " +
                    AudioLibrary.sizeText(item.size) + " · " +
                    AudioLibrary.durationText(item.durationMs) + " · " +
                    java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA)
                        .format(java.util.Date(item.dateAddedSec * 1000))
            h.itemView.setOnClickListener { playAt(h.bindingAdapterPosition) }
            h.del.setOnClickListener {
                val i = h.bindingAdapterPosition
                if (i in shown.indices) confirmDelete(shown[i])
            }
        }
    }

    private class RowVH(
        itemView: View,
        val title: TextView,
        val meta: TextView,
        val del: ImageButton
    ) : RecyclerView.ViewHolder(itemView)
}
