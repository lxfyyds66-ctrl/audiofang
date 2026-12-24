package com.audiofang.app

import android.annotation.SuppressLint
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * 抖音扫码登录：在 WebView 里打开抖音网页版，用抖音 App 扫码登录，
 * 登录成功后自动从 CookieManager 里捞出凭证存起来。
 *
 * 为什么不用 B站 那套纯 API 轮询：抖音 SSO 接口带 a_bogus 签名与设备指纹校验，
 * 自己拼请求很容易失效；让抖音官方页面自己出码最稳。
 */
class DouyinLoginActivity : AppCompatActivity() {
    private lateinit var webView: WebView
    private lateinit var status: TextView
    private lateinit var btnExtract: Button
    private val handler = Handler(Looper.getMainLooper())
    private var saved = false
    // 二维码有效期很短（用户切到抖音 App 的这几秒就可能过期），轮询时顺带检查页面文案，
    // 检测到失效就自动重载出码；reloadGuard 避免一次失效触发连续重载风暴。
    private var reloadGuard = 0L

    /** 抖音网页上表示二维码已作废的字样 */
    private val expiredMarks = listOf("已失效", "已过期", "重新扫码", "二维码已失效")

    /** 抖音登录态的判定字段，出现任意一个即视为已登录。 */
    private val loginMarks = listOf("sessionid=", "sessionid_ss=", "uid_tt=", "sid_tt=")

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        setContentView(R.layout.activity_dy_login)
        webView = findViewById(R.id.webView)
        status = findViewById(R.id.loginStatus)
        btnExtract = findViewById(R.id.btnExtract)
        // 未加载出内容时 WebView 默认是纯白，深色模式会先白闪一下；垫成窗口底色。
        // 抖音网页自己的配色不去动（forceDark 会把登录弹窗画花）。
        webView.setBackgroundColor(UiTheme.window(this))

        findViewById<Button>(R.id.btnReload).setOnClickListener {
            reloadGuard = System.currentTimeMillis()
            webView.loadUrl("https://www.douyin.com/")
            status.text = "已重新载入，请点网页右上角「登录」，用抖音「扫一扫」实时扫码"
        }
        findViewById<Button>(R.id.btnClear).setOnClickListener {
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
            saved = false
            btnExtract.isEnabled = false
            webView.reload()
            status.text = "已清除，请重新扫码登录"
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            // 关键适配：桌面版页面很宽，按视口宽度缩放加载，否则内容撑不满且难滑动
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            // 桌面 UA：抖音桌面网页版才有扫码登录弹窗
            userAgentString = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) { checkCookie() }
        }
        webView.loadUrl("https://www.douyin.com/")

        btnExtract.isEnabled = false
        status.text = "点网页右上角「登录」出码后，务必用抖音 App 首页右上角「扫一扫」" +
                "对着屏幕实时扫码——用相册识别或扫截图会被抖音拒绝" +
                "（提示「该抖音二维码用于登录，为保障安全…」）。检测到登录态会自动保存。"
        btnExtract.setOnClickListener { extract(save = true, manual = true) }
        pollLoop()
    }

    /** 每 2 秒查一次 CookieManager，登录成功就自动提取。 */
    private fun pollLoop() {
        handler.postDelayed(object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed) return
                if (!saved) checkCookie()
                if (!saved) checkExpired()
                if (!saved) handler.postDelayed(this, 2000)
            }
        }, 2000)
    }

    /**
     * 二维码过期时页面只会把「已失效，请重新扫码」画在弹窗里，不会写 Cookie，
     * 光靠 checkCookie 永远等不到。这里读一次页面文本，命中失效字样就自动重载出码。
     */
    private fun checkExpired() {
        val now = System.currentTimeMillis()
        if (now - reloadGuard < 8000) return
        runCatching {
            webView.evaluateJavascript(
                "(function(){var b=document.body;return b?(b.innerText||'').slice(0,4000):''})()"
            ) { raw ->
                if (saved) return@evaluateJavascript
                val txt = raw ?: return@evaluateJavascript
                val hit = expiredMarks.firstOrNull { txt.contains(it) } ?: return@evaluateJavascript
                reloadGuard = System.currentTimeMillis()
                status.text = "二维码已失效（$hit），正在自动重新出码，请稍等再扫"
                runCatching { webView.loadUrl("https://www.douyin.com/") }
            }
        }
    }

    private fun currentCookie(): String =
        (CookieManager.getInstance().getCookie("https://www.douyin.com") ?: "")
            .replace(Regex("[\\u0000-\\u001f]"), "")

    private fun checkCookie() {
        val ck = currentCookie()
        val hit = loginMarks.firstOrNull { ck.contains(it) }
        if (hit != null) {
            btnExtract.isEnabled = true
            status.text = "已检测到登录态（${hit.dropLast(1)}），正在自动保存……"
            extract(save = true, manual = false)
        }
    }

    private fun extract(save: Boolean, manual: Boolean) {
        if (saved) return
        val ck = currentCookie()
        if (loginMarks.none { ck.contains(it) }) {
            if (manual) Toast.makeText(this, "还没检测到登录凭证，请先在网页里扫码登录", Toast.LENGTH_SHORT).show()
            return
        }
        val header = DouyinApi.cookieHeader(ck)
        if (header.isBlank()) {
            if (manual) Toast.makeText(this, "Cookie 解析为空，请重试", Toast.LENGTH_SHORT).show()
            return
        }
        Prefs.dyCookie = header
        CookieManager.getInstance().flush()
        saved = true
        btnExtract.isEnabled = false
        val n = header.split(";").size
        Toast.makeText(this, "抖音登录成功，已保存 $n 条 Cookie", Toast.LENGTH_LONG).show()
        handler.removeCallbacksAndMessages(null)
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
    }
}
