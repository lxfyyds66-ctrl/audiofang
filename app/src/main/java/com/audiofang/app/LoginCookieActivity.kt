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
 * 登录 / Cookie 设置：B站登录、抖音登录、油管 Cookie 三栏，每栏尾部一个「检测」按钮。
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
        findViewById<Button>(R.id.btnDyLogin).setOnClickListener { showCookieDialog() }
        findViewById<Button>(R.id.btnYtCookie).setOnClickListener { showCookieDialog() }
        findViewById<Button>(R.id.btnBiliCheck).setOnClickListener { check(BILI) }
        findViewById<Button>(R.id.btnDyCheck).setOnClickListener { check(DY) }
        findViewById<Button>(R.id.btnYtCheck).setOnClickListener { check(YT) }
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

    /** 同一栏重复点「检测」时忽略，避免并发请求把状态写乱。 */
    private fun check(row: Int) {
        if (!busy.add(row)) return
        view(row).text = "检测中……"
        uiScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    when (row) {
                        BILI -> StatusText.bili()
                        DY -> StatusText.douyin()
                        else -> StatusText.youtube(this@LoginCookieActivity)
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
     * 抖音 + 油管两个 Cookie 输入框。
     *
     * 抖音在 v1.7.0 起只走这条路：网页登录二维码有效期极短，且只认抖音 App 内实时扫，
     * 扫截图或从相册识别都会被服务端拒绝，链路不受我们控制。
     * 改为让用户在浏览器里登录抖音后用 Cookie-Editor 导出 JSON 或 cookies.txt，
     * 在此粘贴或「从文件导入」。解析与存储复用既有链路
     * （DouyinApi.cookieHeader 规范化 → Prefs.dyCookie），不新增字段，
     * 判重、节流、冷却逻辑零改动。
     */
    private fun showCookieDialog() {
        val dyCount = if (Prefs.dyCookie.isBlank()) 0 else Prefs.dyCookie.split(";").size
        val boxDy = EditText(this).apply {
            hint = "粘贴抖音 Cookie（Cookie-Editor 导出的 JSON，或 cookies.txt 全文）"
            minLines = 4
            maxLines = 10
            gravity = Gravity.TOP
            setText(Prefs.dyCookie)
            UiTheme.input(this)
        }
        val ytCount = if (Prefs.ytCookie.isBlank()) 0 else Prefs.ytCookie.split(";").size
        val boxYt = EditText(this).apply {
            hint = "粘贴 YouTube Cookie（火狐 Cookie-Editor 导出的 JSON，或 cookies.txt 全文）"
            minLines = 6
            maxLines = 12
            gravity = Gravity.TOP
            setText(Prefs.ytCookie)
            UiTheme.input(this)
        }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 12, 48, 12)
            addView(TextView(this@LoginCookieActivity).apply {
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                text = "YouTube Cookie（当前 " + ytCount + " 条）"
                UiTheme.title(this)
            })
            addView(TextView(this@LoginCookieActivity).apply {
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                text = "抖音 Cookie（当前 " + dyCount + " 条）"
                UiTheme.title(this)
            })
            addView(boxDy)
            addView(TextView(this@LoginCookieActivity).apply {
                setPadding(0, 14, 0, 0)
                textSize = 12f
                text = "先在浏览器或抖音 App 里登录抖音，再用 Cookie-Editor 导出 JSON 粘到上面；" +
                        "也可以「从文件导入」导出的 Cookie 文件。留空则保持原值不变。"
                UiTheme.caption(this)
            })
            addView(boxYt)
            addView(TextView(this@LoginCookieActivity).apply {
                setPadding(0, 16, 0, 0)
                textSize = 12f
                text = "留空保存不会清空已有 Cookie；「从文件导入」会按内容自动判断该写入哪一栏。"
                UiTheme.caption(this)
            })
        }
        val wrap = android.widget.ScrollView(this).apply { addView(inner) }

        AlertDialog.Builder(this)
            .setTitle("Cookie 设置（抖音 / 油管）")
            .setView(wrap)
            .setNeutralButton("从文件导入") { _, _ -> pickCookieFile() }
            .setPositiveButton("保存") { _, _ ->
                var msg = ""
                val dTxt = boxDy.text.toString().trim()
                if (dTxt.isNotEmpty()) {
                    val h = DouyinApi.cookieHeader(dTxt, "douyin.com")
                    if (h.isBlank()) {
                        Toast.makeText(this, "抖音 Cookie 解析为空，请检查格式", Toast.LENGTH_LONG).show()
                    } else {
                        Prefs.dyCookie = h
                        msg += "抖音 " + h.split(";").size + " 条 "
                        check(DY)
                    }
                }
                val txt = boxYt.text.toString().trim()
                if (txt.isNotEmpty()) Prefs.ytCookie = YoutubeClient.sanitizeCookie(txt)
                val n = if (Prefs.ytCookie.isBlank()) 0 else Prefs.ytCookie.split(";").size
                Toast.makeText(this, "已保存：" + msg + "YouTube " + n + " 条", Toast.LENGTH_SHORT).show()
                check(YT)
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
                // 先按抖音域名过滤试一次：能解析出 douyin 域的条目就当抖音 Cookie，
                // 否则走油管路径。同一份导出文件通常只属于一个站点，不会误判。
                val dyHeader = DouyinApi.cookieHeader(text, "douyin.com")
                val looksDouyin = text.contains("douyin.com", true) && dyHeader.isNotBlank()
                if (looksDouyin) {
                    Prefs.dyCookie = dyHeader
                    val n = dyHeader.split(";").size
                    Toast.makeText(this, "已导入：抖音 " + n + " 条", Toast.LENGTH_LONG).show()
                    check(DY)
                } else {
                    val sanitized = YoutubeClient.sanitizeCookie(text)
                    if (sanitized.isNotBlank()) {
                        Prefs.ytCookie = sanitized
                        val n = sanitized.split(";").size
                        Toast.makeText(this, "已导入：YouTube " + n + " 条", Toast.LENGTH_LONG).show()
                        check(YT)
                    } else {
                        Toast.makeText(this, "文件内容为空或格式无法识别", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        } catch (e: Exception) {
            Toast.makeText(this, "读取文件失败：" + (e.message ?: "未知错误"), Toast.LENGTH_SHORT).show()
        }
    }

    private fun pickCookieFile() {
        pickCookieLauncher.launch("*/*")
    }

    companion object {
        private const val BILI = 0
        private const val DY = 1
        private const val YT = 2
    }
}
