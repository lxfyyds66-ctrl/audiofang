package com.audiofang.app

import android.content.ComponentName
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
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
    private val btnMode: android.widget.TextView = root.findViewById(R.id.btnMode)
    private val btnSleep: android.widget.TextView = root.findViewById(R.id.btnSleep)
    private val collectionRow: LinearLayout = root.findViewById(R.id.collectionRow)
    private val collectionScroll: View = root.findViewById(R.id.collectionScroll)

    private var controller: MediaController? = null
    private var connecting = false
    private var pendingPlay: Int = -1

    private var all: List<AudioLibrary.AudioItem> = emptyList()
    private var shown: List<AudioLibrary.AudioItem> = emptyList()
    private var filter = AudioLibrary.ALL
    private var collection: String? = null
    private var loading = false

    private val adapter = RowAdapter()

    init {
        // 不设 LayoutManager 的 RecyclerView 是「静默空白」——不报错也不显示，最容易漏
        list.layoutManager = LinearLayoutManager(activity)
        list.adapter = adapter
        buildChips()
        btnPlayPause.setOnClickListener { toggle() }
        // 不用 seekToPrevious()：它在当前位置靠后时先回到本条开头，用户听来就是"没切歌"
        btnPrev.setOnClickListener {
            withController { c ->
                val i = c.currentMediaItemIndex
                runCatching { if (i > 0) c.seekTo(i - 1, 0L) else c.seekTo(0L) }
            }
        }
        btnNext.setOnClickListener { withController { it.seekToNext() } }
        // 播放顺序只改 controller：会回调到服务的 onRepeatModeChanged 统一落盘并刷通知，
        // 界面自己不去写 Prefs，否则两处状态会打架
        btnMode.setOnClickListener {
            withController { c ->
                runCatching {
                    // 顺序值派生出 repeat 与 shuffle 两个维度，必须一起落地；
                    // 只改 repeatMode 的话随机播放永远开不起来。
                    // 落盘仍由服务的 onRepeatModeChanged / onShuffleModeEnabledChanged 负责，
                    // 界面不自己写 Prefs，避免两处状态打架。
                    val nx = PlayMode.nextOrder(PlayMode.orderOf(c.repeatMode, c.shuffleModeEnabled))
                    c.shuffleModeEnabled = PlayMode.shuffleOf(nx)
                    c.repeatMode = PlayMode.repeatOf(nx)
                }
            }
        }
        btnSleep.setOnClickListener { askSleep() }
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
        override fun onShuffleModeEnabledChanged(enabled: Boolean) = syncFromPlayer()
        override fun onEvents(player: Player, events: Player.Events) = syncFromPlayer()
    }

    /** 定时关闭：选档位后广播给服务，由服务在播放循环里判定到点 */
    private fun askSleep() {
        AlertDialog.Builder(activity)
            .setTitle("定时关闭")
            .setItems(SleepTimer.choiceLabels().toTypedArray()) { _, which ->
                val v = SleepTimer.choiceValues()[which]
                val i = android.content.Intent(AudioPlayerService.ACTION_SLEEP_SET)
                    .setPackage(activity.packageName)
                    .putExtra(AudioPlayerService.EXTRA_SLEEP, v)
                if (v == -2) {
                    askSleepCustom()
                    return@setItems
                }
                activity.sendBroadcast(i)
                SleepTimer.start(v)
                btnSleep.text = SleepTimer.label()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 自定义分钟：本地限幅 + 交给服务同一个入口，避免两条路径口径不一致 */
    private fun askSleepCustom() {
        val input = android.widget.EditText(activity).apply {
            hint = "1~" + SleepTimer.MAX_MINUTES + " 分钟"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(SleepTimer.customMinutes.takeIf { it > 0 }?.toString() ?: "20")
            UiTheme.input(this)
        }
        AlertDialog.Builder(activity)
            .setTitle("自定义定时")
            .setMessage("到点会暂停播放（不销毁播放器），期间通知栏卡片同步显示剩余时间。")
            .setView(android.widget.ScrollView(activity).apply { addView(input) })
            .setPositiveButton("确定") { _, _ ->
                val raw = input.text.toString().trim().toIntOrNull() ?: 0
                if (raw <= 0) {
                    Toast.makeText(activity, "请输入大于 0 的分钟数", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val eff = SleepTimer.setCustom(raw)
                val i = android.content.Intent(AudioPlayerService.ACTION_SLEEP_SET)
                    .setPackage(activity.packageName)
                    .putExtra(AudioPlayerService.EXTRA_SLEEP, eff)
                activity.sendBroadcast(i)
                btnSleep.text = SleepTimer.label()
                Toast.makeText(activity, "已设定 " + eff + " 分钟后暂停", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun syncFromPlayer() {
        val c = controller ?: return
        btnPlayPause.setImageResource(if (c.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        // 顺序标签一律从播放器读，不在界面里另存一份
        btnMode.text = "顺序：" + PlayMode.label(PlayMode.orderOf(c.repeatMode, c.shuffleModeEnabled))
        btnSleep.text = SleepTimer.label()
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
            // 定时剩余秒数要在播放页自己走，不能等播放器事件（暂停时没有事件）
            btnSleep.text = SleepTimer.label()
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
            if (data.isNotEmpty())
                withContext(Dispatchers.IO) { Favorites.prune(data.map { it.id }.toSet()) }
            render()
        }
    }

    private fun render() {
        shown = when (filter) {
            AudioLibrary.ALL -> all
            AudioLibrary.FAV -> {
                val ids = Favorites.idsIn(collection)
                all.filter { it.id in ids }
            }
            else -> all.filter { it.platform == filter }
        }
        collectionScroll.visibility = if (filter == AudioLibrary.FAV) View.VISIBLE else View.GONE
        if (filter == AudioLibrary.FAV) renderCollections()
        adapter.notifyDataSetChanged()
    }

    /** 二级收藏夹：全部收藏 + 用户自建名称 + 「新建」入口。 */
    private fun renderCollections() {
        collectionRow.removeAllViews()
        val d = activity.resources.displayMetrics.density
        fun mk(label: String, on: Boolean, act: () -> Unit) = Button(activity).apply {
            text = label
            textSize = 11f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            setPadding((10 * d).toInt(), 0, (10 * d).toInt(), 0)
            UiTheme.roundButton(this)
            setTextColor(ContextCompat.getColor(
                activity, if (on) R.color.af_brand else R.color.af_text_body))
            setTypeface(null, if (on) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = (6 * d).toInt() }
            setOnClickListener { act() }
        }
        /** 可长按的收藏标签：自建集合给「重命名 / 删除」，默认收藏只允许改名防误删 */
        fun mkLong(label: String, on: Boolean, canDelete: Boolean, act: () -> Unit) =
            Button(activity).apply {
                text = label
                textSize = 11f
                isAllCaps = false
                minWidth = 0
                minimumWidth = 0
                setPadding((10 * d).toInt(), 0, (10 * d).toInt(), 0)
                UiTheme.roundButton(this)
                setTextColor(ContextCompat.getColor(
                    activity, if (on) R.color.af_brand else R.color.af_text_body))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (6 * d).toInt() }
                setOnClickListener { act() }
                setOnLongClickListener {
                    val opts = if (canDelete)
                        arrayOf("重命名此收藏夹", "删除此收藏夹")
                    else arrayOf("重命名此收藏夹")
                    AlertDialog.Builder(activity)
                        .setTitle(label)
                        .setItems(opts) { _, which ->
                            if (which == 0) renameCollection(label)
                            else deleteCollection(label)
                        }
                        .setNegativeButton("取消", null)
                        .show()
                    true
                }
            }
        collectionRow.addView(mk("全部收藏", collection == null) { collection = null; render() })
        Favorites.allNames().forEach { name ->
            collectionRow.addView(mkLong(name, name == collection, name != Favorites.DEFAULT) {
                collection = name; render()
            })
        }
        collectionRow.addView(mk("＋新建", false) { createCollection() })
    }

    private fun createCollection() {
        val box = EditText(activity).apply {
            hint = "收藏夹名称（不超过 24 字）"
            maxLines = 1
            UiTheme.input(this)
        }
        AlertDialog.Builder(activity)
            .setTitle("新建收藏夹")
            .setView(box)
            .setPositiveButton("创建") { _, _ ->
                val n = box.text.toString().trim()
                if (Favorites.create(n)) { collection = n; render() }
                else Toast.makeText(activity, "创建失败：名字为空、过长或已存在", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 重命名收藏夹（默认收藏不可改，与 Favorites.rename 的保护一致） */
    private fun renameCollection(old: String) {
        val box = EditText(activity).apply {
            setText(old)
            hint = "新名称（不超过 24 字）"
            maxLines = 1
            UiTheme.input(this)
        }
        AlertDialog.Builder(activity)
            .setTitle("重命名「" + old + "」")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val n = box.text.toString().trim()
                if (Favorites.rename(old, n)) {
                    if (collection == old) collection = n
                    render()
                    Toast.makeText(activity, "已重命名为「" + n + "」", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(activity, "改名失败：默认收藏不可改名，或名字为空/过长/已存在",
                        Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 删除收藏夹。只删这个分组本身，不删里面的音频文件——
     * 用户要的是整理收藏列表，不是删掉已下载内容，误删文件是不可逆的。
     */
    private fun deleteCollection(name: String) {
        AlertDialog.Builder(activity)
            .setTitle("删除「" + name + "」")
            .setMessage("只删除这个收藏夹本身，里面的音频文件和「默认收藏」记录都不会被删。")
            .setPositiveButton("删除") { _, _ ->
                Favorites.drop(name)
                // 正在看的就是它时必须复位，否则列表会指向不存在的集合而显示空白
                if (collection == name) collection = null
                render()
                Toast.makeText(activity, "已删除收藏夹「" + name + "」", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 长按：把这条音频加入/移出某个收藏夹。 */
    private fun askFavorite(item: AudioLibrary.AudioItem) {
        val cols = Favorites.allNames()
        val already = Favorites.belonging(item.id)
        val labels = ArrayList<String>()
        cols.forEach { labels += (if (item.id in Favorites.idsIn(it)) "移出「" else "加入「") + it + "」" }
        labels += "新建收藏夹"
        if (already.isNotEmpty()) labels += "从所有收藏夹移除"
        AlertDialog.Builder(activity)
            .setTitle(item.title)
            .setItems(labels.toTypedArray()) { _, which ->
                val pick = labels[which]
                when {
                    pick == "新建收藏夹" -> createCollectionThenFavorite(item)
                    pick == "从所有收藏夹移除" -> { Favorites.removeFromAll(item.id); render() }
                    pick.startsWith("加入") -> {
                        val name = pick.removePrefix("加入「").removeSuffix("」")
                        Favorites.toggle(name, item.id); render()
                    }
                    pick.startsWith("移出") -> {
                        val name = pick.removePrefix("移出「").removeSuffix("」")
                        Favorites.toggle(name, item.id); render()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun createCollectionThenFavorite(item: AudioLibrary.AudioItem) {
        val box = EditText(activity).apply { hint = "收藏夹名称"; maxLines = 1; UiTheme.input(this) }
        AlertDialog.Builder(activity)
            .setTitle("新建并收藏")
            .setView(box)
            .setPositiveButton("创建") { _, _ ->
                val n = box.text.toString().trim()
                if (!Favorites.create(n)) {
                    Toast.makeText(activity, "名字为空、过长或已存在", Toast.LENGTH_SHORT).show()
                } else {
                    Favorites.toggle(n, item.id)
                    filter = AudioLibrary.FAV; collection = n
                    buildChips(); render()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun buildChips() {
        filterRow.removeAllViews()
        val specs = listOf(
            AudioLibrary.ALL to "全部",
            AudioLibrary.BILI to "B站",
            AudioLibrary.DOUYIN to "抖音",
            AudioLibrary.YOUTUBE to "油管",
            AudioLibrary.EXTRACT to "本地",
            AudioLibrary.FAV to "收藏"
        )
        filterRow.removeAllViews()
        val gap = (4 * activity.resources.displayMetrics.density).toInt()
        for ((key, label) in specs) {
            val b = Button(activity).apply {
                text = label
                textSize = 12f
                minWidth = 0
                isAllCaps = false
                minimumWidth = 0
                setPadding(0, 0, 0, 0)
                // 等宽 weight=1 铺满整行，内容居中
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = if (key == AudioLibrary.ALL) 0 else gap
                }
                UiTheme.roundButton(this)
                setOnClickListener {
                    filter = key
                    if (key != AudioLibrary.FAV) collection = null
                    buildChips(); render()
                }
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
        b.alpha = if (selected) 1f else 0.85f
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
                Favorites.removeFromAll(item.id)
                CoverStore.delete(activity, CoverStore.keyFor(item.platform, item.title))
                all = all.filterNot { it.id == item.id }
                render()
                Toast.makeText(activity, "已删除", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun AudioLibrary.AudioItem.toMediaItem(): MediaItem {
        val mb = MediaMetadata.Builder().setTitle(title)
        // 封面优先内联字节：URI 要跨进程读取，受权限与加载器实现影响，
        // 而 artworkData 直接进平台 metadata，系统卡片拿来就能画 —— 这是"没封面"最稳的解法。
        // 内联同时给 contentUri，供只认 URI 的消费方使用。
        val key = CoverStore.keyFor(platform, title)
        CoverStore.artworkBytes(activity, key)?.let {
            mb.setArtworkData(it, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        }
        CoverStore.contentUri(activity, key)?.let { mb.setArtworkUri(it) }
        // 必须带时长，否则系统卡片的进度条没有量程，表现就是"进度条不动"
        if (durationMs > 0) mb.setDurationMs(durationMs)
        return MediaItem.Builder()
            .setMediaId(id.toString())
            .setUri(uri)
            .setMediaMetadata(mb.build())
            .build()
    }

    // ---------------- 行视图 ----------------

    private inner class RowAdapter : RecyclerView.Adapter<RowVH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowVH {
            val d = activity.resources.displayMetrics.density
            val row = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, (12 * d).toInt(), 0, (12 * d).toInt())
                // 必须显式给条目根视图 MATCH_PARENT，否则 LinearLayoutManager 用默认的
                // WRAP_CONTENT，整行按内容收缩，weight=1 失效，删除图标就会跟着文字跑
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val texts = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val title = TextView(parent.context).apply {
                textSize = 14f
                // 名称完整显示：不限行数、不省略（长标题换行，行高自适应）
                maxLines = 6
                UiTheme.body(this)
            }
            val meta = TextView(parent.context).apply {
                textSize = 12f
                setPadding(0, 4, 0, 0)
                UiTheme.caption(this)
            }
            texts.addView(title)
            texts.addView(meta)
            // 固定宽度的右列：图标不再"跟着文件名跑"，所有行右缘对齐且离屏幕边有留白
            val del = ImageButton(parent.context).apply {
                setContentDescription("删除该音频")
                setImageResource(R.drawable.ic_delete)
                setBackgroundResource(android.R.color.transparent)
                scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                setPadding(0, (8 * d).toInt(), (6 * d).toInt(), (8 * d).toInt())
                layoutParams = LinearLayout.LayoutParams((40 * d).toInt(), (32 * d).toInt()).apply {
                    marginEnd = (2 * d).toInt()
                }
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
            h.itemView.setOnLongClickListener {
                val i = h.bindingAdapterPosition
                if (i in shown.indices) askFavorite(shown[i])
                true
            }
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
