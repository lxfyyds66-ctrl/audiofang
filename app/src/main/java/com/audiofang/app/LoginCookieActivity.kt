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
 * v1.6.16 起抖音也支持手动粘贴/导入 Cookie（作为扫码失败的兜底通道），
 * 解析与存储仍走 DouyinApi.cookieHeader + Prefs.dyCookie，判重与节流逻辑零改动。
 *
 * 与 1.5.1 的差别只有两处：
 * 1) 抖音不再提供手动粘贴 Cookie 的入口（只留扫码登录），但扫码存凭证的路径、
 *    DouyinApi.cookieHeader 规范化、Prefs.dyCookie 存储全部原样复用；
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
        findViewById<Button>(R.id.btnDyLogin).setOnClickListener {
            startActivity(Intent(this, DouyinLoginActivity::class.java))
        }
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
     * 抖音这一栏是 v1.6.16 加回来的：抖音网页登录二维码有效期极短，且只认 App 内
     * 「扫一扫」实时扫——用相册识别/扫截图会被抖音拒绝（用户真机提示
     * 「该抖音二维码用于登录，为保障安全，请使用抖音扫一扫进行扫码」）。
     * 扫码通道不是我们能控制的，所以必须给一条不依赖扫码的备选路径：
     * 用户在 Firefox + Cookie-Editor 里导出抖音 Cookie，直接粘贴或从文件导入。
     * 存储与解析完全复用既有链路：DouyinApi.cookieHeader 规范化 → Prefs.dyCookie，
     * 不新增字段、不改动判重与节流逻辑。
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
                text = "抖音优先用扫码登录；若总提示「请使用抖音扫一扫进行扫码」，" +
                        "改用浏览器登录抖音后在这里粘贴 Cookie 即可，无需扫码。"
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
