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

    /** 只剩油管 Cookie 需要粘贴；抖音由扫码自动获取。 */
    private fun showCookieDialog() {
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
            addView(boxYt)
            addView(TextView(this@LoginCookieActivity).apply {
                setPadding(0, 16, 0, 0)
                textSize = 12f
                text = "留空保存不会清空已有 Cookie；抖音 Cookie 由扫码登录自动写入，无需在此填写。"
                UiTheme.caption(this)
            })
        }
        val wrap = android.widget.ScrollView(this).apply { addView(inner) }

        AlertDialog.Builder(this)
            .setTitle("油管 Cookie 设置")
            .setView(wrap)
            .setNeutralButton("从文件导入") { _, _ -> pickCookieFile() }
            .setPositiveButton("保存") { _, _ ->
                val txt = boxYt.text.toString().trim()
                if (txt.isNotEmpty()) Prefs.ytCookie = YoutubeClient.sanitizeCookie(txt)
                val n = if (Prefs.ytCookie.isBlank()) 0 else Prefs.ytCookie.split(";").size
                Toast.makeText(this, "已保存：YouTube " + n + " 条", Toast.LENGTH_SHORT).show()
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
        } catch (e: Exception) {
            Toast.makeText(this, "读取文件失败：" + (e.message ?: "未知错误"), Toast.LENGTH_SHORT).show()
        }
    }

    private fun pickCookieFile() {
        pickCookieLauncher.launch("text/*")
    }

    companion object {
        private const val BILI = 0
        private const val DY = 1
        private const val YT = 2
    }
}
