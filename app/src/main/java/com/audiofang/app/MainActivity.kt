package com.audiofang.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.ListView
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var input: EditText
    private lateinit var loginStatus: TextView
    private lateinit var taskList: LinearLayout
    private val listener = { runOnUiThread { renderTasks() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        setContentView(R.layout.activity_main)

        val swipeRefresh = findViewById<androidx.swiperefreshlayout.widget.SwipeRefreshLayout>(R.id.swipeRefresh)
        swipeRefresh.setOnRefreshListener {
            renderTasks()
            refreshLogin()
            // 状态刷新是异步的，稍后收起指示器
            swipeRefresh.postDelayed({ swipeRefresh.isRefreshing = false }, 900)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ActivityCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        input = findViewById(R.id.input)
        loginStatus = findViewById(R.id.loginStatus)
        taskList = findViewById(R.id.taskList)
        // 应用内深色模式开关：三档循环，切档后 AppCompatDelegate 会重建当前 Activity，
        // 文案在重建后的 onCreate 里重新取，不需要手动刷新。
        findViewById<Button>(R.id.btnTheme).apply {
            text = UiTheme.label()
            setOnClickListener {
                Prefs.themeMode = UiTheme.next()
                UiTheme.applyToApp()
            }
        }
        findViewById<Button>(R.id.btnStart).setOnClickListener { startFromInput() }
        findViewById<Button>(R.id.btnLogin).setOnClickListener { startActivity(Intent(this, LoginActivity::class.java)) }
        findViewById<Button>(R.id.btnDyLogin).setOnClickListener { startActivity(Intent(this, DouyinLoginActivity::class.java)) }
        findViewById<Button>(R.id.btnDyCookie).setOnClickListener { showCookieDialog() }
        findViewById<Button>(R.id.btnUpdateEngine).setOnClickListener {
            uiScope.launch {
                Toast.makeText(this@MainActivity, "正在更新 yt-dlp 引擎…", Toast.LENGTH_SHORT).show()
                val (ok, msg) = withContext(Dispatchers.IO) { YoutubeClient.updateEngine(this@MainActivity) }
                Toast.makeText(this@MainActivity, if (ok) msg else "更新失败: $msg", Toast.LENGTH_LONG).show()
                refreshLogin()
            }
        }

        findViewById<Button>(R.id.btnExtract).setOnClickListener { startActivity(Intent(this, ExtractActivity::class.java)) }
        findViewById<Button>(R.id.btnClear).setOnClickListener {
            TaskStore.clearDone()
            Prefs.clearDoneKeys()
        }
        TaskStore.onUpdate(listener)
        intent?.getStringExtra(Intent.EXTRA_TEXT)?.let { input.setText(it) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(Intent.EXTRA_TEXT)?.let { input.setText(it) }
    }

    override fun onResume() {
        super.onResume()
        renderTasks()
        refreshLogin()
    }



    override fun onDestroy() {
        super.onDestroy()
        TaskStore.removeUpdate(listener)
        uiScope.cancel()
    }

    private fun renderTasks() {
        taskList.removeAllViews()
        if (TaskStore.tasks.isEmpty()) {
            val empty = TextView(this).apply {
                text = "暂无任务。粘贴B站/抖音/YouTube链接开始下载，或在「提取视频」页选择本地文件。"
                textSize = 13f
                setPadding(0, 12, 0, 12)
                UiTheme.body(this)
            }
            taskList.addView(empty)
            return
        }
        val tagOf = mapOf("bili" to "B站", "douyin" to "抖音", "youtube" to "YouTube", "extract" to "提取")
        for (t in TaskStore.tasks) {
            val tag = tagOf[t.kind] ?: ""
            val row = TextView(this).apply {
                text = (if (tag.isNotBlank()) "[$tag] " else "") + t.label +
                        "\n" + t.status + (if (t.progress in 1..99) " ${t.progress}%" else "") +
                        (if (t.detail.isNotBlank()) "\n" + t.detail else "")
                textSize = 13f
                setPadding(0, 12, 0, 12)
                UiTheme.body(this)
            }
            taskList.addView(
                row,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
            taskList.addView(View(this).apply {
                setBackgroundColor(UiTheme.divider(context))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
            })
        }
    }

    private fun refreshLogin() {
        uiScope.launch {
            val s = withContext(Dispatchers.IO) { statusLines() }
            loginStatus.text = s
        }
    }

    private fun statusLines(): String {
        val lines = mutableListOf<String>()
        val sd = Prefs.sessdata
        if (sd.isBlank()) {
            lines += "B站：未登录（只能下 64/132/192K 档 AAC，点「登录B站」解锁 Hi-Res）"
        } else when (BiliApi.isLoggedIn()) {
            true -> {
                val left = BiliApi.daysLeft(sd)
                lines += if (left != null && left < 7) "B站：登录有效（约 ${left.toInt().coerceAtLeast(0)} 天内到期，建议重扫）" else "B站：登录有效"
            }
            false -> lines += "B站：登录已过期，请点「登录B站」重新扫码"
            null -> lines += "B站：暂时无法确认，按当前凭证继续"
        }
        lines += when (YoutubeClient.checkCookie()) {
            YoutubeClient.CookieState.MISSING -> "YouTube：未配置 Cookie（不配也能用，但易被验证拦截）"
            YoutubeClient.CookieState.VALID -> "YouTube：Cookie 有效｜引擎 " + YoutubeClient.engineVersion(this) + if (YoutubeClient.isEngineStale(this)) "（偏旧，点「更新引擎」）" else ""
            YoutubeClient.CookieState.INVALID -> "YouTube：Cookie 已失效，请在 Cookie 设置里重新粘贴"
            YoutubeClient.CookieState.UNKNOWN -> "YouTube：Cookie 已配置（网络原因无法确认，按现状继续）"
        }
        val dy = Prefs.dyCookie
        lines += when {
            dy.isBlank() -> "抖音：未配置 Cookie（单视频可用，合集常需要）"
            Regex("(^|;)\\s*sessionid=").containsMatchIn(dy) -> "抖音：Cookie 已配置（含登录态）"
            else -> "抖音：Cookie 已配置（未含登录字段，合集可能受限）"
        }
        return lines.joinToString("\n")
    }

    private fun classify(text: String): String? {
        val u = text.lowercase()
        return when {
            "bilibili.com" in u || "b23.tv" in u || Regex("BV[A-Za-z0-9]{10}").containsMatchIn(text) -> "bili"
            "douyin.com" in u || "iesdouyin.com" in u -> "douyin"
            "youtube.com" in u || "youtu.be" in u -> "youtube"
            else -> null
        }
    }

    private fun startFromInput() {
        val text = input.text.toString().trim()
        if (text.isEmpty()) {
            Toast.makeText(this, "先粘贴链接或分享文字", Toast.LENGTH_SHORT).show()
            return
        }
        when (classify(text)) {
            "bili" -> startBili(text)
            "douyin" -> startDouyin(text)
            "youtube" -> startYoutube(text)
            else -> Toast.makeText(this, "无法识别的链接；支持B站 / 抖音 / YouTube", Toast.LENGTH_LONG).show()
        }
    }

    // ---------------- B站 ----------------

    private fun startBili(text: String) {
        uiScope.launch {
            try {
                val info = withContext(Dispatchers.IO) {
                    BiliApi.ensureBuvid()
                    val (ident, _) = BiliApi.parseInput(text)
                    BiliApi.view(ident)
                }
                choosePages(info)
            } catch (e: Exception) {
                Toast.makeText(this@MainActivity, e.message ?: "解析失败", Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * 通用多选对话框：默认全不选，顶部带「全选」开关。
     * B站分P / 抖音合集 / YouTube 播放列表 共用，保证三处交互一致。
     * onConfirm 收到选中项的下标（按原顺序）。
     */
    private fun showMultiSelect(title: String, items: List<String>, onConfirm: (List<Int>) -> Unit) {
        if (items.isEmpty()) return
        val density = resources.displayMetrics.density
        val checked = BooleanArray(items.size)
        var syncing = false

        val header = CheckBox(this).apply {
            setPadding((16 * density).toInt(), (14 * density).toInt(),
                       (16 * density).toInt(), (10 * density).toInt())
            textSize = 14f
            UiTheme.title(this)
        }
        val list = ListView(this).apply {
            choiceMode = ListView.CHOICE_MODE_MULTIPLE
            // 系统布局 simple_list_item_multiple_choice 的文字色不跟随应用主题，
            // 深色档下会发灰看不清，这里逐项覆写成应用自己的正文色。
            adapter = object : ArrayAdapter<String>(
                this@MainActivity, android.R.layout.simple_list_item_multiple_choice, items
            ) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val v = super.getView(position, convertView, parent)
                    (v as? android.widget.TextView)?.let { UiTheme.body(it) }
                    return v
                }
            }
        }

        fun refreshHeader() {
            val n = checked.count { it }
            syncing = true
            header.isChecked = (n == items.size)
            header.text = if (n == 0) "全选（共 " + items.size + " 项）"
                          else "全选（已选 " + n + "/" + items.size + "）"
            syncing = false
        }

        // 注意参数顺序是 (parent, view, position, id)
        list.setOnItemClickListener { _, _, position, _ ->
            checked[position] = list.isItemChecked(position)
            refreshHeader()
        }
        header.setOnCheckedChangeListener { _, isChecked ->
            if (syncing) return@setOnCheckedChangeListener
            for (i in items.indices) { checked[i] = isChecked; list.setItemChecked(i, isChecked) }
            refreshHeader()
        }
        refreshHeader()

        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(header)
            addView(list, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.5f).toInt()))
        }

        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(wrap)
            .setPositiveButton("下载所选") { _, _ ->
                val sel = checked.indices.filter { checked[it] }
                if (sel.isEmpty()) Toast.makeText(this, "一个都没选", Toast.LENGTH_SHORT).show()
                else onConfirm(sel)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun choosePages(info: BiliApi.VideoInfo) {
        if (info.pages.size <= 1) {
            Engine.enqueue(JobSpec.Bili(info.title, info.bvid, info.pages, listOf(1)))
            startServiceAndClearInput(1)
            return
        }
        val names = info.pages.map { "P" + it.page + "  " + it.part }
        showMultiSelect(info.title + "（共" + info.pages.size + "P）", names) { sel ->
            val chosen = sel.map { info.pages[it].page }
            Engine.enqueue(JobSpec.Bili(info.title, info.bvid, info.pages, chosen))
            startServiceAndClearInput(chosen.size)
        }
    }

    // ---------------- 抖音 ----------------

    private fun startDouyin(text: String) {
        uiScope.launch {
            try {
                val urls = Regex("https?://[A-Za-z0-9./?=&_%~#:+@,;!*-]+").findAll(text)
                    .map { it.value }
                    .toList()
                    .flatMap { Regex("(?=https?://)").split(it).filter { s -> s.isNotBlank() } }
                    .map { DouyinApi.tidy(it) }
                    .filter { "douyin.com" in it.lowercase() }
                    .distinct()
                if (urls.isEmpty()) {
                    Toast.makeText(this@MainActivity, "没找到抖音链接", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                if (urls.size > 1) {
                    enqueueDouyin(urls, null)
                    return@launch
                }
                Toast.makeText(this@MainActivity, "识别抖音链接中……", Toast.LENGTH_SHORT).show()
                val collection = withContext(Dispatchers.IO) { DouyinApi.expand(urls.first(), text) }
                if (collection == null) {
                    enqueueDouyin(urls, null)
                } else {
                    chooseEpisodes(collection)
                }
            } catch (e: Exception) {
                Toast.makeText(this@MainActivity, e.message ?: "解析失败", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** 抖音合集：勾选式选集（和) */
    private fun chooseEpisodes(c: DouyinApi.Collection) {
        showMultiSelect(c.name + "（共 " + c.episodes.size + " 个）",
                        c.episodes.map { it.name }) { sel ->
            enqueueDouyin(sel.map { c.episodes[it].url }, c.name)
        }
    }

    private fun enqueueDouyin(items: List<String>, folder: String?) {
        Engine.enqueue(JobSpec.Douyin(items, folder))
        startServiceAndClearInput(items.size)
    }

    // ---------------- YouTube ----------------

    private fun startYoutube(text: String) {
        // yt-dlp 直接处理 YouTube URL，无需手动解析 videoId
        val url = text.trim()
        if (!url.contains("youtube.com") && !url.contains("youtu.be")) {
            Toast.makeText(this, "不是有效的 YouTube 链接", Toast.LENGTH_SHORT).show()
            return
        }

        // 提速：链接里根本没有 list 参数时，直接按单视频下，省掉一次 yt-dlp 冷启动探测
        val looksLikeList = url.contains("list=") || url.contains("/playlist") || url.contains("videoseries")
        if (!looksLikeList) {
            enqueueYoutube(listOf(url), null)
            return
        }

        // 自动判定：能读到列表就弹勾选，读不到就直接当单视频下载，不再让用户选
        uiScope.launch {
            val probing = AlertDialog.Builder(this@MainActivity)
                .setTitle("识别链接类型...")
                .setMessage("正在判断这是单视频还是播放列表")
                .setCancelable(false)
                .create()
            probing.show()

            val pl = withContext(Dispatchers.IO) {
                YoutubeClient.getPlaylistInfo(this@MainActivity, url)
            }
            probing.dismiss()

            if (pl.success && pl.entries.size > 1) {
                showYoutubeChooser(pl)
            } else {
                enqueueYoutube(listOf(url), null)
            }
        }
    }

    /** 播放列表勾选框（自动识别到列表后调用）。 */
    private fun showYoutubeChooser(pl: YoutubeClient.PlaylistInfo) {
        showMultiSelect(pl.title.ifBlank { "播放列表" } + "（共 " + pl.entries.size + " 个）",
                        pl.entries.map { it.second }) { sel ->
            Engine.enqueue(JobSpec.Youtube(sel.map { pl.entries[it].first }, pl.title.ifBlank { null }))
            startServiceAndClearInput(sel.size)
        }
    }

    private fun expandAndChooseYoutube(url: String) {
        uiScope.launch {
            val d = AlertDialog.Builder(this@MainActivity)
                .setTitle("读取播放列表...").setCancelable(false).create()
            d.show()
            val pl = withContext(Dispatchers.IO) { YoutubeClient.getPlaylistInfo(this@MainActivity, url) }
            d.dismiss()
            if (pl.success && pl.entries.isNotEmpty()) showYoutubeChooser(pl)
            else Toast.makeText(this@MainActivity, "无法读取播放列表: ${pl.error ?: "空"}", Toast.LENGTH_LONG).show()
        }
    }

    private fun enqueueYoutube(items: List<String>, folder: String?) {
        Engine.enqueue(JobSpec.Youtube(items, folder))
        startServiceAndClearInput(items.size)
    }

    // ---------------- 公共 ----------------

    private fun startServiceAndClearInput(count: Int) {
        ContextCompat.startForegroundService(this, Intent(this, DownloadService::class.java))
        Toast.makeText(this, "已加入队列（$count 个任务）", Toast.LENGTH_SHORT).show()
        input.setText("")
    }

    private fun showCookieDialog() {
        val dyCount = if (Prefs.dyCookie.isBlank()) 0 else Prefs.dyCookie.split(";").size
        val ytCount = if (Prefs.ytCookie.isBlank()) 0 else Prefs.ytCookie.split(";").size

        // YouTube 放最前：抖音已能扫码自动取，这个弹窗主要就是给它用的
        val boxYt = EditText(this).apply {
            hint = "粘贴 YouTube Cookie（火狐 Cookie-Editor 导出的 JSON，或 cookies.txt 全文）"
            minLines = 6
            maxLines = 12
            gravity = android.view.Gravity.TOP
            setText(Prefs.ytCookie)
            UiTheme.input(this)
        }
        // 抖音不回填那一大坨，避免把 YouTube 顶出屏幕；留空表示保持原值
        val boxDy = EditText(this).apply {
            hint = "留空即保持不变；仅在需要手动覆盖时填写"
            minLines = 2
            maxLines = 5
            gravity = android.view.Gravity.TOP
            UiTheme.input(this)
        }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 12, 48, 12)
            addView(TextView(this@MainActivity).apply {
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                text = "YouTube Cookie（当前 " + ytCount + " 条）"
                UiTheme.title(this)
            })
            addView(boxYt)
            addView(TextView(this@MainActivity).apply {
                setPadding(0, 28, 0, 0)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                textSize = 13f
                text = if (dyCount > 0) "抖音 Cookie：已登录 " + dyCount + " 条（扫码自动获取，无需填写）"
                       else "抖音 Cookie：未配置（回首页点「登录抖音」扫码自动获取）"
                UiTheme.title(this)
            })
            addView(TextView(this@MainActivity).apply {
                setPadding(0, 6, 0, 0)
                textSize = 12f
                text = "仅在需要手动覆盖时才粘贴到下面；留空保存不会清空扫码拿到的 Cookie。"
                UiTheme.caption(this)
            })
            addView(boxDy)
        }
        val wrap = android.widget.ScrollView(this).apply { addView(inner) }

        AlertDialog.Builder(this)
            .setTitle("Cookie 设置")
            .setView(wrap)
            .setNeutralButton("从文件导入") { _, _ ->
                pickCookieFile()
            }
            .setPositiveButton("保存") { _, _ ->
                Prefs.ytCookie = YoutubeClient.sanitizeCookie(boxYt.text.toString())
                val dyText = boxDy.text.toString().trim()
                if (dyText.isNotEmpty()) Prefs.dyCookie = DouyinApi.cookieHeader(dyText)
                val nYt = if (Prefs.ytCookie.isBlank()) 0 else Prefs.ytCookie.split(";").size
                val nDy = if (Prefs.dyCookie.isBlank()) 0 else Prefs.dyCookie.split(";").size
                Toast.makeText(this, "已保存：YouTube " + nYt + " 条，抖音 " + nDy + " 条", Toast.LENGTH_SHORT).show()
                refreshLogin()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private val pickCookieLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetContent()
    ) { uri: android.net.Uri? ->
        uri ?: return@registerForActivityResult
        try {
            contentResolver.openInputStream(uri)?.use { ins ->
                val text = ins.bufferedReader().readText()
                val sanitized = YoutubeClient.sanitizeCookie(text)
                val dyOnly = YoutubeClient.sanitizeCookie(text, "douyin")
                if (sanitized.isNotBlank()) {
                    if (dyOnly.isNotBlank()) Prefs.dyCookie = dyOnly
                    Prefs.ytCookie = YoutubeClient.sanitizeCookie(text)
                    val nDy = if (Prefs.dyCookie.isBlank()) 0 else Prefs.dyCookie.split(";").size
                    val nYt = if (Prefs.ytCookie.isBlank()) 0 else Prefs.ytCookie.split(";").size
                    Toast.makeText(this, "已导入：YouTube " + nYt + " 条，抖音 " + nDy + " 条" + (if (dyOnly.isBlank()) "（文件无抖音域，抖音保持原值）" else ""), Toast.LENGTH_LONG).show()
                    refreshLogin()
                } else {
                    Toast.makeText(this, "文件内容为空或格式无法识别", Toast.LENGTH_SHORT).show()
                }
            }
        } catch (e: Exception) {
            Toast.makeText(this, "读取文件失败：" + (e.message ?: "未知错误"), Toast.LENGTH_SHORT).show()
        }
    }

    private fun pickCookieFile() {
        pickCookieLauncher.launch("text/*")
    }
}

