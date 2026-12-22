package com.audiofang.app

import android.graphics.Bitmap
import android.os.Bundle
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LoginActivity : AppCompatActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var qrImage: ImageView
    private lateinit var status: TextView
    private var gen = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        setContentView(R.layout.activity_login)
        qrImage = findViewById(R.id.qrImage)
        status = findViewById(R.id.loginStatus)
        // 二维码位图本身必须是「深点 + 白底」才能被扫出来，深色模式也不能反色。
        // 这里给它垫一块不透明白底圆角卡片，避免暗色页面上出现刺眼的裸白方块。
        qrImage.background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = 12f * resources.displayMetrics.density
            setColor(0xFFFFFFFF.toInt())
        }
        findViewById<Button>(R.id.btnRegen).setOnClickListener { startLogin() }
        startLogin()
    }

    private fun startLogin() {
        gen++
        val myGen = gen
        status.text = "生成二维码……"
        scope.launch {
            try {
                val start = withContext(Dispatchers.IO) {
                    BiliApi.ensureBuvid()
                    BiliApi.qrGenerate()
                }
                if (myGen != gen) return@launch
                val bmp = withContext(Dispatchers.IO) { renderQr(start.url) }
                if (myGen != gen) return@launch
                qrImage.setImageBitmap(bmp)
                status.text = "等待扫码……（二维码已存到 相册/Pictures/音频坊，可在B站App扫码页从相册选择）"
                saveQr(bmp)
                pollLoop(start.key, myGen)
            } catch (e: Exception) {
                status.text = "出错：${e.message}"
            }
        }
    }

    private fun renderQr(content: String): Bitmap {
        val size = 512
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size)
        val b = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        for (x in 0 until size) {
            for (y in 0 until size) {
                b.setPixel(x, y, if (matrix.get(x, y)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
            }
        }
        return b
    }

    private fun saveQr(bmp: Bitmap) {
        try {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, "bili-login-qr.png")
                put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "image/png")
                put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/音频坊")
            }
            val uri = contentResolver.insert(
                android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
            ) ?: return
            contentResolver.openOutputStream(uri)?.use { os ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, os)
            }
        } catch (_: Exception) {
        }
    }

    private suspend fun pollLoop(key: String, myGen: Int) {
        val deadline = System.currentTimeMillis() + 180_000
        while (System.currentTimeMillis() < deadline && !isFinishing && myGen == gen) {
            val res = withContext(Dispatchers.IO) {
                try { BiliApi.qrPoll(key) } catch (_: Exception) { BiliApi.QrPoll.Waiting }
            }
            when (res) {
                is BiliApi.QrPoll.Success -> {
                    Prefs.sessdata = res.sessdata
                    Toast.makeText(this, "登录成功", Toast.LENGTH_SHORT).show()
                    finish()
                    return
                }
                BiliApi.QrPoll.Expired -> {
                    status.text = "二维码已过期，请点「重新生成二维码」"
                    return
                }
                BiliApi.QrPoll.Scanned -> status.text = "已扫码，请在B站App里确认登录"
                BiliApi.QrPoll.Waiting -> status.text = "等待扫码……（约3分钟内有效）"
            }
            delay(3000)
        }
        if (myGen == gen && !isFinishing) status.text = "等待超时，请点「重新生成二维码」"
    }

    override fun onDestroy() {
        super.onDestroy()
        gen++
        scope.cancel()
    }
}
