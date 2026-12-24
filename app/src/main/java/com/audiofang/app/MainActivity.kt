package com.audiofang.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.ListView
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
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
    private lateinit var taskList: LinearLayout
    private lateinit var pageHome: View
    private lateinit var pageSettings: View
    private lateinit var pagePlayer: View
    private lateinit var btnTabHome: ImageButton
    private lateinit var btnTabPlayer: ImageButton
    private lateinit var btnTabSettings: ImageButton
    private var playerPage: PlayerPage? = null
    private lateinit var engineStatus: TextView
    private lateinit var versionStatus: TextView
    private var currentPage = 0
    private var engineBusy = false
    private var checking = false
    private var downloading = false
    @Volatile private var downloadPct = 0
    private var latestInfo: UpdateManager.Info? = null
    private var readyApk: java.io.File? = null
    private val versionHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val listener = { runOnUiThread { renderTasks() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        setContentView(R.layout.activity_main)

        val swipeRefresh = findViewById<androidx.swiperefreshlayout.widget.SwipeRefreshLayout>(R.id.swipeRefresh)
        swipeRefresh.setOnRefreshListener {
            renderTasks()
            swipeRefresh.postDelayed({ swipeRefresh.isRefreshing = false }, 600)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ActivityCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        input = findViewById(R.id.input)
        taskList = findViewById(R.id.taskList)
        pageHome = findViewById(R.id.pageHome)
        pageSettings = findViewById(R.id.pageSettings)
        pagePlayer = findViewById(R.id.pagePlayer)
        btnTabHome = findViewById(R.id.btnTabHome)
        btnTabPlayer = findViewById(R.id.btnTabPlayer)
        btnTabSettings = findViewById(R.id.btnTabSettings)
        engineStatus = findViewById(R.id.engineStatus)
        versionStatus = findViewById(R.id.versionStatus)

        // 底部三个按钮切页。主题切档会重建 Activity，所以把当前页存进实例状态，
        // 否则在设置页改完主题会被弹回首页。
        btnTabHome.setOnClickListener { showPage(0) }
        btnTabPlayer.setOnClickListener { showPage(1) }
        btnTabSettings.setOnClickListener { showPage(2) }
        showPage(savedInstanceState?.getInt(KEY_PAGE, 0) ?: 0)

        findViewById<Button>(R.id.btnStart).setOnClickListener { startFromInput() }
        findViewById<Button>(R.id.btnExtract).setOnClickListener {
            startActivity(Intent(this, ExtractActivity::class.java))
        }
        findViewById<Button>(R.id.btnClear).setOnClickListener {
            TaskStore.clearDone()
            Prefs.clearDoneKeys()
        }

        // 设置页四行：登录/Cookie 进二级页，引擎检测自动更新，主题三档循环，版本更新跳发布页
        findViewById<Button>(R.id.btnOpenLoginCookie).setOnClickListener {
            startActivity(Intent(this, LoginCookieActivity::class.java))
        }
        findViewById<Button>(R.id.btnEngineCheck).setOnClickListener { checkEngine() }
        findViewById<Button>(R.id.btnTheme).apply {
            text = UiTheme.label()
            setOnClickListener {
                Prefs.themeMode = UiTheme.next()
                UiTheme.applyToApp()
            }
        }
        findViewById<Button>(R.id.btnVersionUpdate).setOnClickListener { versionAction() }
        findViewById<Button>(R.id.btnOpenSound).setOnClickListener {
            startActivity(Intent(this, SoundActivity::class.java))
        }

        buildIconSelfCheck()

        TaskStore.onUpdate(listener)
        intent?.getStringExtra(Intent.EXTRA_TEXT)?.let { input.setText(it) }
    }

    /**
     * 通知图标自检面板（设置页最底部）。
     *
     * 四轮都在改图标，每轮都只能靠通知截图猜"系统那边到底画了什么"，效率太低。
     * 这个面板把三条来源直接画在屏幕上，并标出系统返回的 drawable 类型：
     * 哪一格是蓝紫网格机器人，问题就在那一层；三格都正常而通知首行仍是机器人，
     * 就是该 ROM 的图标缓存或按包名映射，应用侧到边界。
     * 顶部同时显示版本号，杜绝"改的是新版、测的是旧版"这种误判。
     */
    private fun buildIconSelfCheck() {
        val host = (pageSettings as? android.widget.ScrollView)?.getChildAt(0) as? ViewGroup ?: return
        val d = resources.displayMetrics.density
        val cell = (56 * d).toInt()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun head(t: String) = TextView(this).apply {
            text = t
            textSize = 16f
            setPadding(0, (18 * d).toInt(), 0, (2 * d).toInt())
            UiTheme.title(this)
        }
        fun cap(t: String) = TextView(this).apply {
            text = t
            textSize = 12f
            setPadding(0, (2 * d).toInt(), 0, 0)
            UiTheme.caption(this)
        }
        col.addView(head("通知图标自检"))
        val pi = runCatching { packageManager.getPackageInfo(packageName, 0) }.getOrNull()
        val code = if (Build.VERSION.SDK_INT >= 28) pi?.longVersionCode?.toString()
                   else pi?.versionCode?.toString()
        col.addView(cap("当前版本 " + (pi?.versionName ?: "?") + "（versionCode " + (code ?: "?") +
                        "）· 系统返回的图标类型 " + AppIcon.kind(this)))
        col.addView(cap("下面三格依次是：系统给的 app 图标、通知小图标资源、bg+fg 手工叠加。" +
                        "哪一格画成蓝紫网格机器人，问题就在那一层。三格正常而首行仍是机器人，" +
                        "并不等于系统不可控——同屏第三方应用能正常显示，继续用下面的对照实验缩小范围。"))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        fun addCell(label: String, bmp: Bitmap?) {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, (8 * d).toInt(), (12 * d).toInt(), 0)
            }
            box.addView(android.widget.ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(cell, cell)
                if (bmp != null) setImageBitmap(bmp) else setImageResource(R.drawable.ic_stat_audio)
                setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.af_btn_bg))
            })
            box.addView(cap(label))
            row.addView(box)
        }

        addCell("系统 app 图标", AppIcon.bitmap(this))
        addCell("ic_stat_audio", runCatching {
            ContextCompat.getDrawable(this, R.drawable.ic_stat_audio)?.let { toBmp(it, cell) }
        }.getOrNull())
        addCell("mipmap 直取", runCatching {
            ContextCompat.getDrawable(this, R.mipmap.ic_launcher)?.let { toBmp(it, cell) }
        }.getOrNull())
        col.addView(row)
        val probe = Button(this).apply {
            text = "发送 4 条对照通知"
            setPadding((14 * d).toInt(), (10 * d).toInt(), (14 * d).toInt(), (10 * d).toInt())
            UiTheme.roundButton(this)
        }
        probe.setOnClickListener { sendIconProbe() }
        col.addView(probe)
        col.addView(cap("本轮只测一个变量：图标是不是「透明底+纯白剪影」。" +
                        "A/C/D 用剪影，B 用之前的彩色方块作对照。若 A/C/D 正常而 B 是机器人，" +
                        "就证明规范才是原因；四条全是机器人，才轮到怀疑系统侧。"))
        host.addView(col)
    }

    /**
     * 四路对照实验：一次把"首行到底取什么"这个变量铺开测完。
     *
     * 前六轮每次只改一种写法、等一轮真机反馈，太慢。这里同时发四条普通通知，
     * 覆盖两个从未同时验证过的维度——资源目录（mipmap 对 drawable）与附加通道
     * （反射头部图标、largeIcon）。标题自证形式，一张截图即可定位。
     */
    private fun sendIconProbe() {
        val nm = getSystemService(NotificationManager::class.java)
        runCatching {
            nm.createNotificationChannel(
                NotificationChannel(PROBE_CHANNEL, "图标对照实验", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val ic = AppIcon.bitmap(this)
        var sent = 0
        // 上一轮四路（mipmap / drawable / 反射 / largeIcon）全部失败，
        // 说明变量不在目录也不在附加通道，而在图标本身是不是「透明底纯白剪影」。
        // 这一轮四路围绕剪影这一个变量铺开，其中 B 是已知的错误形式，用作对照组。
        val cases = listOf(
            Triple(1, "A 剪影(规范)", R.drawable.ic_stat_audio),
            Triple(2, "B 彩色方块(对照)", R.mipmap.ic_launcher),
            Triple(3, "C 剪影+SERVICE类", R.drawable.ic_stat_audio),
            Triple(4, "D 剪影+反射头部", R.drawable.ic_stat_audio)
        )
        for ((id, title, res) in cases) {
            val b = NotificationCompat.Builder(this, PROBE_CHANNEL)
                .setContentTitle(title)
                .setContentText("看这一行左侧是什么图形")
                .setSmallIcon(res)
                .setOngoing(false)
                .setSilent(true)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
            if (id == 3) b.setCategory(NotificationCompat.CATEGORY_SERVICE)
            if (id == 4) {
                val n4 = AppIcon.withHeadIcon(b.build(), this)
                runCatching { NotificationManagerCompat.from(this).notify(900 + id, n4) }.onSuccess { sent++ }
                continue
            }
            val n = b.build()
            runCatching { NotificationManagerCompat.from(this).notify(900 + id, n) }.onSuccess { sent++ }
        }
        Toast.makeText(this, "已发送 $sent/4 条对照通知，请下拉通知中心截图", Toast.LENGTH_LONG).show()
    }

    private fun toBmp(dr: android.graphics.drawable.Drawable, sz: Int): Bitmap {
        val bmp = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        dr.setBounds(0, 0, sz, sz)
        dr.draw(c)
        return bmp
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(Intent.EXTRA_TEXT)?.let { input.setText(it) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_PAGE, currentPage)
    }

    override fun onResume() {
        super.onResume()
        renderTasks()
        refreshSettings()
        if (currentPage == 1) playerPage()?.onShown()
    }

    override fun onPause() {
        super.onPause()
        playerPage?.onHidden()
    }



    override fun onDestroy() {
        super.onDestroy()
        playerPage?.onDestroy()
        playerPage = null
        TaskStore.removeUpdate(listener)
        uiScope.cancel()
    }

    /** 播放页第一次用到时才建，避免冷启动就多一次 MediaStore 查询。 */
    private fun playerPage(): PlayerPage =
        playerPage ?: PlayerPage(this, pagePlayer).also { playerPage = it }

    private fun renderTasks() {
        taskList.removeAllViews()
        if (TaskStore.tasks.isEmpty()) {
            val empty = TextView(this).apply {
                text = "暂无任务。粘贴b站/抖音/油管视频链接点「在线转换」，或用「本地转换」抽取手机里的视频音轨。"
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

    // ---------------- 两页切换与设置页 ----------------

    /** 首页只留「贴链接 + 在线/本地转换 + 任务列表」，登录/Cookie/引擎/主题/版本都在第二页。 */
    private fun showPage(page: Int) {
        currentPage = page
        pageHome.visibility = if (page == 0) View.VISIBLE else View.GONE
        pagePlayer.visibility = if (page == 1) View.VISIBLE else View.GONE
        pageSettings.visibility = if (page == 2) View.VISIBLE else View.GONE
        if (page == 1) {
            playerPage().onShown()
        } else {
            playerPage?.onHidden()
        }
        UiTheme.tintIcon(btnTabHome, page == 0)
        UiTheme.tintIcon(btnTabPlayer, page == 1)
        UiTheme.tintIcon(btnTabSettings, page == 2)
    }

    /** 设置页两行状态：引擎版本与当前版本号，都是本地读取，不联网。 */
    private fun refreshSettings() {
        findViewById<Button>(R.id.btnTheme).text = UiTheme.label()
        engineStatus.text = runCatching { "yt-dlp 引擎 " + YoutubeClient.engineVersion(this) }
            .getOrDefault("yt-dlp 引擎未就绪，点「检测」重试")
        soundStatusText()
        if (!checking && !downloading) {
            versionStatus.text = UpdateManager.buildLabel(this) +
                    if (readyApk?.exists() == true) "（安装包已就绪）" else "（未检查）"
        }
    }

    /** 检测引擎：updateEngine 内部就是「查新版→有就换」，所以检测即更新。 */
    private fun checkEngine() {
        if (engineBusy) return
        engineBusy = true
        engineStatus.text = "正在检测 yt-dlp 引擎版本……"
        uiScope.launch {
            val (ok, msg) = withContext(Dispatchers.IO) { YoutubeClient.updateEngine(this@MainActivity) }
            engineStatus.text = if (ok) msg else "检测失败：" + msg
            Toast.makeText(this@MainActivity, if (ok) msg else "更新失败: $msg", Toast.LENGTH_LONG).show()
            engineBusy = false
        }
    }

    // ---------------- 应用内更新 ----------------

    /** 三态推进：未检查→查；有新版→下；下好且校验通过→拉起安装。 */
    private fun versionAction() {
        val ready = readyApk
        val info = latestInfo
        when {
            downloading -> return
            ready != null && ready.exists() -> launchInstall(ready)
            info != null -> downloadUpdate(info)
            else -> checkUpdate()
        }
    }

    private fun checkUpdate() {
        if (checking) return
        checking = true
        latestInfo = null
        readyApk = null
        versionStatus.text = "正在检查新版本……"
        uiScope.launch {
            val r = withContext(Dispatchers.IO) { UpdateManager.check(this@MainActivity) }
            checking = false
            when (r) {
                is UpdateManager.Check.UpToDate -> {
                    versionStatus.text = UpdateManager.buildLabel(this@MainActivity) + "（已是最新）"
                    setVersionButton("检测")
                }
                is UpdateManager.Check.Newer -> {
                    latestInfo = r.info
                    versionStatus.text = "发现新版本 v" + r.info.version +
                            "（" + AudioLibrary.sizeText(r.info.apkSize) + "）"
                    setVersionButton("下载")
                }
                is UpdateManager.Check.Failed -> {
                    versionStatus.text = r.message
                    setVersionButton("重试")
                }
            }
        }
    }

    private fun downloadUpdate(info: UpdateManager.Info) {
        if (!UpdateManager.canInstall(this)) {
            Toast.makeText(this, "需要先授权「安装未知应用」", Toast.LENGTH_LONG).show()
            runCatching { startActivity(UpdateManager.installPermissionIntent(this)) }
                .onFailure { Toast.makeText(this, "打不开授权页，请到系统设置里手动开启", Toast.LENGTH_LONG).show() }
            return
        }
        downloading = true
        downloadPct = 0
        setVersionButton("下载中")
        uiScope.launch {
            val (file, note) = withContext(Dispatchers.IO) {
                UpdateManager.download(this@MainActivity, info) { downloadPct = it }
            }
            downloading = false
            if (file != null) {
                readyApk = file
                versionStatus.text = "已下载并校验通过" +
                        (if (note != null) "（" + note + "）" else "") + "，点「安装」继续"
                setVersionButton("安装")
            } else {
                versionStatus.text = note ?: "下载失败"
                setVersionButton("重试")
            }
        }
        startPctPoller()
    }

    /** 进度用 volatile 字段中转，避免在 IO 线程里反向调度主线程协程。 */
    private fun startPctPoller() {
        versionHandler.removeCallbacks(pctRunnable)
        versionHandler.post(pctRunnable)
    }

    private val pctRunnable = object : Runnable {
        override fun run() {
            if (!downloading) {
                versionHandler.removeCallbacks(this)
                return
            }
            versionStatus.text = "下载中 " + downloadPct + "%"
            versionHandler.postDelayed(this, 300)
        }
    }

    private fun launchInstall(file: java.io.File) {
        try {
            startActivity(UpdateManager.installIntent(this, file))
            versionStatus.text = "已在系统安装页，确认后即可覆盖升级（Cookie 与记录保留）"
            setVersionButton("重新安装")
        } catch (e: Exception) {
            Toast.makeText(this, "拉不起安装页：" + (e.message ?: ""), Toast.LENGTH_LONG).show()
        }
    }

    private fun soundStatusText() {
        findViewById<TextView>(R.id.soundStatus).text = if (AudioFx.supported()) {
            "系统均衡器 ${AudioFx.bandCount()} 段｜当前「${Prefs.soundActive}」"
        } else {
            "本机系统均衡器不可用（保持原声）"
        }
    }

    private fun setVersionButton(text: String) {
        findViewById<Button>(R.id.btnVersionUpdate).text = text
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
            Engine.enqueue(JobSpec.Bili(info.title, info.bvid, info.pages, listOf(1), info.pic))
            startServiceAndClearInput(1)
            return
        }
        val names = info.pages.map { "P" + it.page + "  " + it.part }
        showMultiSelect(info.title + "（共" + info.pages.size + "P）", names) { sel ->
            val chosen = sel.map { info.pages[it].page }
            Engine.enqueue(JobSpec.Bili(info.title, info.bvid, info.pages, chosen, info.pic))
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

    companion object {
        private const val KEY_PAGE = "audiofang.page"
        private const val PROBE_CHANNEL = "icon_probe"
    }
}
