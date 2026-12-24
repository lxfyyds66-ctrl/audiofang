package com.audiofang.app

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 登录 / Cookie 设置：B站登录、抖音 Cookie、油管 Cookie 三栏，每栏尾部一个「检测」按钮。
 *
 * v1.7.1 起两个 Cookie 各开各的弹窗（此前同窗两框，标签与输入框错位，用户分不清），
 * 并且油管那栏「检测」会连带探测更新 yt-dlp 引擎（设置页的引擎栏已删除）。
 *
 * v1.7.0 起抖音不再走网页扫码，改为直接粘贴/导入 Cookie：官方登录二维码有效期极短，
 * 且只认抖音 App 内实时扫，扫截图或从相册识别都会被服务端拒绝——这条链路完全不受我们
 * 控制，真机实测走不通。解析与存储仍走 DouyinApi.cookieHeader + Prefs.dyCookie。
 *
 * 与 1.5.1 的差别只有两处：
 * 1) 抖音入口从网页扫码改为「保存 Cookie」（v1.7.0），底层存储字段与
 *    DouyinApi.cookieHeader 规范化全部原样复用；
 * 2) 状态从首页那一整块文本拆成三栏，判定逻辑搬进 StatusText，没有改判据。
 *
 * Cookie 文本仍然只进 Prefs（SharedPreferences），落盘给 yt-dlp 用的 cookies.txt 由
 * YoutubeClient 写在 cacheDir，进 HTTP 头必过 cookieHeader()——第五节第 5 条不变。
 */
class LoginCookieActivity : AppCompatActivity() {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var biliStatus: TextView
    private lateinit var dyStatus: TextView
    private lateinit var ytStatus: TextView
    private val busy = HashSet<Int>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        setContentView(R.layout.activity_login_cookie)
        biliStatus = findViewById(R.id.biliStatus)
        dyStatus = findViewById(R.id.dyStatus)
        ytStatus = findViewById(R.id.ytStatus)

        findViewById<Button>(R.id.btnBiliLogin).setOnClickListener {
            startActivity(Intent(this, LoginActivity::class.java))
        }
        findViewById<Button>(R.id.btnDyLogin).setOnClickListener { showDouyinDialog() }
        findViewById<Button>(R.id.btnYtCookie).setOnClickListener { showYoutubeDialog() }
        findViewById<Button>(R.id.btnBiliCheck).setOnClickListener { check(BILI, manual = true) }
        findViewById<Button>(R.id.btnDyCheck).setOnClickListener { check(DY, manual = true) }
        findViewById<Button>(R.id.btnYtCheck).setOnClickListener { check(YT, manual = true) }
        findViewById<Button>(R.id.btnBack).setOnClickListener { finish() }
    }

    override fun onResume() {
        super.onResume()
        refreshAll()
    }

    override fun onDestroy() {
        super.onDestroy()
        uiScope.cancel()
    }

    private fun refreshAll() {
        check(BILI); check(DY); check(YT)
    }

    /**
     * 同一栏重复点「检测」时忽略，避免并发请求把状态写乱。
     *
     * manual=true 代表用户主动点了该栏的「检测」。油管那栏在手动检测时会连带探测并
     * 更新 yt-dlp 引擎（updateEngine 内部就是「查新版→有就换」）——设置页原来的
     * 「引擎设置」栏已按要求删掉，这个能力必须搬到油管这一栏上，否则用户没法升级引擎。
     * 进页面时的自动刷新 manual=false：换引擎要联网下载替换，慢且费流量，不该由刷新触发。
     */
    private fun check(row: Int, manual: Boolean = false) {
        if (!busy.add(row)) return
        view(row).text = if (manual && row == YT) "检测中（含引擎探测与更新）……" else "检测中……"
        uiScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    when (row) {
                        BILI -> StatusText.bili()
                        DY -> StatusText.douyin()
                        else -> {
                            val base = StatusText.youtube(this@LoginCookieActivity)
                            if (!manual) base
                            else {
                                val (ok, msg) = YoutubeClient.updateEngine(this@LoginCookieActivity)
                                base + "\n" + (if (ok) "引擎：" + msg else "引擎检测失败：" + msg)
                            }
                        }
                    }
                }.getOrElse { "检测失败：" + (it.message ?: "未知错误") }
            }
            view(row).text = text
            busy.remove(row)
        }
    }

    private fun view(row: Int): TextView = when (row) {
        BILI -> biliStatus
        DY -> dyStatus
        else -> ytStatus
    }

    /**
     * 抖音 Cookie 弹窗：只管抖音。
     *
     * v1.7.0 把两个输入框塞进同一个弹窗，而且我把两段标题连续 addView 在输入框之前，
     * 结果界面上先并排出现「YouTube Cookie」和「抖音 Cookie」两个标签、下面才是编辑区，
     * 标签和输入框对不上号——用户完全分不清哪格贴哪个站点。那是排版 bug，
     * 不只是设计偏好问题。v1.7.1 拆成一窗一站点，标题即站点。
     */
    private fun showDouyinDialog() {
        val n0 = if (Prefs.dyCookie.isBlank()) 0 else Prefs.dyCookie.split(";").size
        val box = EditText(this).apply {
            hint = "粘贴抖音 Cookie（Cookie-Editor 导出的 JSON，或 cookies.txt 全文）"
            minLines = 8
            maxLines = 14
            gravity = Gravity.TOP
            setText(Prefs.dyCookie)
            UiTheme.input(this)
        }
        AlertDialog.Builder(this)
            .setTitle("抖音 Cookie（当前 " + n0 + " 条）")
            .setView(wrapDialog(box, "在浏览器或抖音 App 里登录抖音，用 Cookie-Editor 导出后粘贴到这里。" +
                    "留空保存不会清空已有 Cookie。"))
            .setNeutralButton("从文件导入") { _, _ -> pickDyLauncher.launch("*/*") }
            .setPositiveButton("保存") { _, _ ->
                val txt = box.text.toString().trim()
                if (txt.isEmpty()) {
                    Toast.makeText(this, "未填写，保持原值不变", Toast.LENGTH_SHORT).show()
                } else {
                    val h = DouyinApi.cookieHeader(txt, "douyin.com")
                    if (h.isBlank()) {
                        Toast.makeText(this, "抖音 Cookie 解析为空，请检查格式", Toast.LENGTH_LONG).show()
                    } else {
                        Prefs.dyCookie = h
                        Toast.makeText(this, "已保存：抖音 " + h.split(";").size + " 条",
                            Toast.LENGTH_LONG).show()
                    }
                }
                check(DY)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 油管 Cookie 弹窗：只管油管。 */
    private fun showYoutubeDialog() {
        val n0 = if (Prefs.ytCookie.isBlank()) 0 else Prefs.ytCookie.split(";").size
        val box = EditText(this).apply {
            hint = "粘贴 YouTube Cookie（火狐 Cookie-Editor 导出的 JSON，或 cookies.txt 全文）"
            minLines = 8
            maxLines = 14
            gravity = Gravity.TOP
            setText(Prefs.ytCookie)
            UiTheme.input(this)
        }
        AlertDialog.Builder(this)
            .setTitle("油管 Cookie（当前 " + n0 + " 条）")
            .setView(wrapDialog(box, "保存后可点本栏「检测」，会顺带探测并更新 yt-dlp 引擎。" +
                    "留空保存不会清空已有 Cookie。"))
            .setNeutralButton("从文件导入") { _, _ -> pickYtLauncher.launch("*/*") }
            .setPositiveButton("保存") { _, _ ->
                val txt = box.text.toString().trim()
                if (txt.isEmpty()) {
                    Toast.makeText(this, "未填写，保持原值不变", Toast.LENGTH_SHORT).show()
                } else {
                    Prefs.ytCookie = YoutubeClient.sanitizeCookie(txt)
                    val n = if (Prefs.ytCookie.isBlank()) 0 else Prefs.ytCookie.split(";").size
                    Toast.makeText(this, "已保存：油管 " + n + " 条", Toast.LENGTH_LONG).show()
                }
                check(YT)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 两个弹窗共用同一套排布：一个输入框加一段说明，保证观感一致。 */
    private fun wrapDialog(box: EditText, hint: String): android.widget.ScrollView {
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 12, 48, 12)
            addView(box)
            addView(TextView(this@LoginCookieActivity).apply {
                setPadding(0, 14, 0, 0)
                textSize = 12f
                text = hint
                UiTheme.caption(this)
            })
        }
        return android.widget.ScrollView(this).apply { addView(inner) }
    }

    /** 导入入口一栏一个，各写各的字段，不再靠猜文件内容决定写到哪。 */
    private val pickDyLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetContent()
    ) { uri: android.net.Uri? ->
        uri ?: return@registerForActivityResult
        readFileCookie(uri, DY)
    }

    private val pickYtLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetContent()
    ) { uri: android.net.Uri? ->
        uri ?: return@registerForActivityResult
        readFileCookie(uri, YT)
    }

    private fun readFileCookie(uri: android.net.Uri, row: Int) {
        val text = runCatching {
            contentResolver.openInputStream(uri)?.use { it.bufferedReader().readText() } ?: ""
        }.getOrElse {
            Toast.makeText(this, "读取文件失败：" + (it.message ?: "未知错误"),
                Toast.LENGTH_LONG).show()
            return
        }
        if (row == DY) {
            val h = DouyinApi.cookieHeader(text, "douyin.com")
            if (h.isBlank()) {
                Toast.makeText(this, "文件里没解析出抖音 Cookie", Toast.LENGTH_SHORT).show()
            } else {
                Prefs.dyCookie = h
                Toast.makeText(this, "已导入：抖音 " + h.split(";").size + " 条",
                    Toast.LENGTH_LONG).show()
            }
            check(DY)
        } else {
            val sanitized = YoutubeClient.sanitizeCookie(text)
            if (sanitized.isBlank()) {
                Toast.makeText(this, "文件内容为空或格式无法识别", Toast.LENGTH_SHORT).show()
            } else {
                Prefs.ytCookie = sanitized
                Toast.makeText(this, "已导入：油管 " + sanitized.split(";").size + " 条",
                    Toast.LENGTH_LONG).show()
            }
            check(YT)
        }
    }

    companion object {
        private const val BILI = 0
        private const val DY = 1
        private const val YT = 2
    }
}
