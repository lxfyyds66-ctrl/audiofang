package com.audiofang.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.net.Uri
import android.util.Log
import androidx.media3.common.util.BitmapLoader
import com.google.common.util.concurrent.ListenableFuture
import java.io.File
import java.security.MessageDigest

/**
 * 封面：转换成功时抓一张平台图存进 cacheDir/covers/，播放时喂给 Media3 与通知栏。
 *
 * 全部失败都静默（封面是锦上添花，绝不能拖累下载结果）。
 *
 * 键的规则只有一条：**必须与 MediaStore 显示名同源**。
 * 入库时显示名是 safeName 处理过的，播放时又按 stripExt(显示名) 反查，
 * 所以这里一律用净化后的名字做键 —— 传原始标题会让含 / : " * ? 等字符的
 * B站标题永远查不到封面（v1.6.6 的 B站无封面就是这么来的）。
 */
object CoverStore {
    private const val TAG = "CoverStore"
    private const val DIR = "covers"
    private const val UA =
        "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"

    fun keyFor(platform: String, title: String): String = platform + "|" + title

    /** 对外公开：通知层按同一个键取本地封面文件 */
    fun fileFor(ctx: Context, key: String): File {
        val md = MessageDigest.getInstance("SHA-1")
        val name = md.digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(File(ctx.cacheDir, DIR).apply { mkdirs() }, name)
    }

    /** 已存在就跳过；任何异常都不外抛 */
    fun save(ctx: Context, key: String, url: String?): Boolean {
        val real = normalize(url) ?: return false
        val f = fileFor(ctx, key)
        if (f.exists() && f.length() > 0) return true
        return runCatching {
            val bytes = fetchBytes(real) ?: return false
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            if (opts.outWidth <= 0) return false
            val bmp = decodeScaled(bytes, 512) ?: return false
            f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            bmp.recycle()
            true
        }.onFailure { Log.w(TAG, "cover save failed: ${it.message}") }.getOrDefault(false)
    }

    /** 通知/锁屏用的内联字节，再压到最长边 256、JPEG70，避免撑爆 Binder 事务 */
    fun artworkBytes(ctx: Context, key: String): ByteArray? {
        val f = fileFor(ctx, key)
        if (!f.exists() || f.length() <= 0) return null
        return runCatching {
            val src = BitmapFactory.decodeFile(f.path) ?: return null
            val scaled = if (maxOf(src.width, src.height) <= 256) src
            else {
                val r = 256f / maxOf(src.width, src.height)
                Bitmap.createScaledBitmap(
                    src, (src.width * r).toInt().coerceAtLeast(1),
                    (src.height * r).toInt().coerceAtLeast(1), true
                ).also { if (it !== src) src.recycle() }
            }
            val out = java.io.ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 70, out)
            if (scaled !== src) scaled.recycle() else src.recycle()
            out.toByteArray()
        }.getOrNull()
    }

    /**
     * 给媒体元数据用的 URI。必须是 content://：
     * 通知与锁屏由 system_server 渲染，它没有权限打开本应用私有目录的 file://。
     */
    fun contentUri(ctx: Context, key: String): Uri? {
        val f = fileFor(ctx, key)
        if (!f.exists() || f.length() <= 0) return null
        return runCatching {
            androidx.core.content.FileProvider.getUriForFile(
                ctx, ctx.packageName + ".fileprovider", f
            )
        }.getOrNull()
    }

    fun delete(ctx: Context, key: String) {
        val f = fileFor(ctx, key)
        runCatching { if (f.exists()) f.delete() }
    }

    /** 图床防盗链：B站与抖音的图都要求匹配的 Referer，ytimg 不需要 */
    fun applyReferer(conn: java.net.HttpURLConnection, url: String) {
        conn.setRequestProperty("User-Agent", UA)
        when {
            "hdslb.com" in url -> conn.setRequestProperty("Referer", "https://www.bilibili.com/")
            "douyin" in url || "ixigua" in url || "pstatp" in url || "byteimg" in url ->
                conn.setRequestProperty("Referer", "https://www.douyin.com/")
        }
    }

    /**
     * 归一化封面地址：
     * - 去掉 JSON 里残留的 \/ 转义
     * - //host/... 补成 https:
     * - B站图床的 http:// 一律升级 https://
     */
    fun normalize(url: String?): String? {
        var u = url?.trim()?.replace("\\/", "/") ?: return null
        if (u.isBlank()) return null
        if (u.startsWith("//")) u = "https:" + u
        if (!u.startsWith("http")) return null
        if (u.startsWith("http://") && (u.contains("hdslb.com") || u.contains("bilibili.com"))) {
            u = "https://" + u.substringAfter("://")
        }
        return u
    }

    /**
     * 取字节。
     *
     * 两处必须自己处理（真因经实测确认，见 README 第五节第 30 条）：
     * 1) 只能用 normalize 之后的地址发请求 —— 上一版算完 real 却仍传原始 url，
     *    归一化等于没生效。而 normalize 现在会把 hdslb/bilibili 的 http 升成 https，
     *    因为 targetSdk 34 且清单未开 usesCleartextTraffic，Android 9 起系统默认
     *    禁止明文流量，http:// 的图在真机上必抛 cleartext 异常（沙箱里却能 200，
     *    所以这个 bug 只在手机上出现，也正是"只有 B站没封面"的原因）；
     * 2) HttpURLConnection.instanceFollowRedirects **不跨协议**跟随 http→https，
     *    而 B站图床正是这么跳的，所以手工跟随（上限 3 跳防环）。
     */
    /**
     * 取封面字节，供 CoverBitmapLoader 复用同一套归一化与跨协议跳转。
     * 注意：只用 normalize 之后的地址发请求。
     */
    fun fetchForLoader(url: String): ByteArray? {
        val real = normalize(url) ?: return null
        return runCatching { fetchBytes(real) }.getOrNull()
    }

    private fun fetchBytes(startUrl: String, hops: Int = 3): ByteArray? {
        var u = startUrl
        var i = 0
        while (i <= hops) {
            i++
            val conn = (java.net.URL(u).openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 15_000
                instanceFollowRedirects = false
            }
            applyReferer(conn, u)
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) return null
                u = if (loc.startsWith("http")) loc else java.net.URL(java.net.URL(u), loc).toString()
                continue
            }
            if (code !in 200..299) {
                conn.disconnect()
                return null
            }
            return conn.inputStream.use { it.readBytes() }.also { conn.disconnect() }
        }
        return null
    }

    private fun decodeScaled(bytes: ByteArray, maxSide: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        var sample = 1
        while (maxOf(opts.outWidth, opts.outHeight) / sample > maxSide * 2) sample *= 2
        val real = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, real)
    }

    /** 无封面时的品牌波形占位图（通知自绘区兜底用） */
    fun brandPlaceholder(): Bitmap? = runCatching {
        val s = 192
        val b = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = LinearGradient(0f, 0f, s.toFloat(), s.toFloat(),
            intArrayOf(0xFF2B53C9.toInt(), 0xFF0E8F86.toInt()), null, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, s.toFloat(), s.toFloat(), p)
        p.shader = null
        p.color = 0xFFFFFFFF.toInt()
        val widths = floatArrayOf(0.09f, 0.055f, 0.12f, 0.06f, 0.09f)
        val heights = floatArrayOf(0.34f, 0.58f, 0.80f, 0.50f, 0.30f)
        var x = s * 0.16f
        for (i in widths.indices) {
            val h = s * heights[i]
            val w = s * widths[i] * 0.5f
            c.drawRoundRect(x, (s - h) / 2, x + w, (s + h) / 2, w / 2, w / 2, p)
            x += w * 2.4f
        }
        b
    }.getOrNull()
}

/**
 * 给 Media3 用的封面加载器。
 *
 * SimpleBitmapLoader 只走 HTTP，读不到存在 cacheDir 的本地封面，
 * 所以 file:// 走本地解码，其余交给 fetchBytes。
 * 返回值需要是 ListenableFuture，而依赖树里只有 Guava 的空壳构件
 * （只有接口、没有 SettableFuture 实现），因此自带一个最小可用的 future。
 */
class CoverBitmapLoader(private val ctx: Context) : BitmapLoader {

    override fun supportsMimeType(mimeType: String): Boolean = mimeType.startsWith("image/")

    override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> {
        val f = BitmapFuture()
        val bmp = runCatching { BitmapFactory.decodeByteArray(data, 0, data.size) }.getOrNull()
        if (bmp != null) f.set(bmp) else f.setException(IllegalArgumentException("无法解码图片"))
        return f
    }

    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> {
        val f = BitmapFuture()
        Thread {
            val bmp = runCatching {
                if (uri.scheme == "file") BitmapFactory.decodeFile(uri.path)
                else CoverStore.fetchForLoader(uri.toString())?.let {
                    BitmapFactory.decodeByteArray(it, 0, it.size)
                }
            }.getOrNull()
            if (bmp != null) f.set(bmp)
            else f.setException(IllegalArgumentException("封面读取失败: $uri"))
        }.start()
        return f
    }

    /** 极简 ListenableFuture：只实现 Media3 用到的那几个方法 */
    private class BitmapFuture : ListenableFuture<Bitmap> {
        private val lock = Any()
        private var value: Bitmap? = null
        private var error: Throwable? = null
        private var done = false
        private var cancelled = false
        private val listeners = ArrayList<Pair<Runnable, java.util.concurrent.Executor>>()

        fun set(v: Bitmap) = synchronized(lock) {
            if (done || cancelled) return
            value = v; done = true; drain()
        }

        fun setException(t: Throwable) = synchronized(lock) {
            if (done || cancelled) return
            error = t; done = true; drain()
        }

        private fun drain() {
            val copy = ArrayList(listeners)
            listeners.clear()
            copy.forEach { (r, e) -> e.execute(r) }
        }

        override fun addListener(listener: Runnable, executor: java.util.concurrent.Executor) =
            synchronized(lock) {
                if (done || cancelled) executor.execute(listener) else listeners += listener to executor
            }

        override fun cancel(mayInterruptIfRunning: Boolean): Boolean = synchronized(lock) {
            if (done) false else { cancelled = true; done = true; drain(); true }
        }

        override fun isCancelled(): Boolean = synchronized(lock) { cancelled }
        override fun isDone(): Boolean = synchronized(lock) { done }

        override fun get(): Bitmap {
            while (!synchronized(lock) { done }) Thread.sleep(10)
            synchronized(lock) {
                if (cancelled) throw java.util.concurrent.CancellationException()
                error?.let { throw java.util.concurrent.ExecutionException(it) }
                return value!!
            }
        }

        override fun get(timeout: Long, unit: java.util.concurrent.TimeUnit): Bitmap {
            val deadline = System.nanoTime() + unit.toNanos(timeout)
            while (!synchronized(lock) { done }) {
                if (System.nanoTime() > deadline) throw java.util.concurrent.TimeoutException()
                Thread.sleep(5)
            }
            return get()
        }
    }
}
