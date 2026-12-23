package com.audiofang.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import androidx.media3.common.util.BitmapLoader
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor

/**
 * 封面：转换成功时顺手把平台给的封面图抓下来存本地，播放时喂给 Media3 做通知栏大图标。
 *
 * 为什么要落本地而不是直接用远端 URL：离线播放时远端图会加载失败，通知栏就空了；
 * 存成本地文件后与音频同生命周期，断网也有封面。
 *
 * 一个必须说清的边界：**只有新版本转换的文件会有封面**。入库文件名是纯标题、不含任何 ID
 * （第五节第 6 条），历史文件没有留下源链接，事后无法回溯封面，只能显示占位。
 */
object CoverStore {
    private const val TAG = "CoverStore"
    private const val DIR = "covers"
    private const val UA =
        "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"

    fun keyFor(platform: String, title: String): String = platform + "|" + title

    /** 通知侧要按同一个键取本地封面文件 */
    fun fileFor(ctx: Context, key: String): File {
        val md = MessageDigest.getInstance("SHA-1")
        val name = md.digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(File(ctx.cacheDir, DIR).apply { mkdirs() }, name)
    }

    /** 已存在就跳过；失败静默——封面只是锦上添花，不能拖累下载主流程。 */
    /** kind: video=视频画面，avatar=作者头像兜底 */
    fun save(ctx: Context, key: String, url: String?, kind: String = "video"): Boolean {
        val real = normalize(url)
        record(key, if (real == null) null else kind + "|" + real)
        if (real.isNullOrBlank()) return false
        val f = fileFor(ctx, key)
        if (f.exists() && f.length() > 0) return true
        return runCatching {
            val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.instanceFollowRedirects = true
            applyReferer(conn, real)
            if (conn.responseCode !in 200..299) return false
            val bytes = conn.inputStream.use { it.readBytes() }
            conn.disconnect()
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            if (opts.outWidth <= 0) return false
            // 缩到最长边 512，避免整张原图常驻缓存目录
            val bmp = decodeScaled(bytes, 512) ?: return false
            f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            bmp.recycle()
            true
        }.onFailure { Log.w(TAG, "cover save failed: ${it.message}") }.getOrDefault(false)
    }

    /**
     * 通知/锁屏用的封面字节。
     *
     * 内联进 metadata 就不存在跨进程读 URI 的权限问题。这里再压一遍到最长边 256、
     * JPEG 质量 70，典型体积 10~20KB —— 平台 metadata 是走 Binder 传的，
     * 直接塞原图有超出事务大小的风险。
     */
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
            scaled.recycle()
            out.toByteArray()
        }.getOrNull()
    }

    /**
     * 给媒体元数据用的 URI。必须是 content://：
     * 通知与锁屏由 system_server 渲染，它没有权限打开本应用私有目录的 file:// 路径。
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

    fun localUri(ctx: Context, key: String): Uri? {
        val f = fileFor(ctx, key)
        return if (f.exists() && f.length() > 0) Uri.fromFile(f) else null
    }

    fun delete(ctx: Context, key: String) {
        runCatching { fileFor(ctx, key).takeIf { it.exists() }?.delete() }
    }

    /** 图床防盗链：B站与抖音的封面都要求匹配的 Referer，ytimg 不需要。 */
    fun applyReferer(conn: java.net.HttpURLConnection, url: String) {
        conn.setRequestProperty("User-Agent", UA)
        when {
            "hdslb.com" in url -> conn.setRequestProperty("Referer", "https://www.bilibili.com/")
            "douyin" in url || "ixigua" in url || "pstatp" in url || "byteimg" in url ->
                conn.setRequestProperty("Referer", "https://www.douyin.com/")
        }
    }

    /** 把地址补成绝对 URL（B站的 pic 常以 // 开头）。 */
    fun normalize(url: String?): String? {
        val u = url?.trim()?.replace("\\/", "/") ?: return null
        if (u.isBlank()) return null
        if (u.startsWith("//")) return "https:" + u
        if (u.startsWith("http")) return u
        return null
    }

    /** 通知侧直接按文件地址取图，顺带回填缓存，避免同一张图反复试。 */
    fun fetchNow(ctx: Context, uriOrUrl: String): Bitmap? {
        return runCatching {
            if (uriOrUrl.startsWith("file:")) {
                BitmapFactory.decodeFile(Uri.parse(uriOrUrl).path)
            } else {
                val conn = java.net.URL(uriOrUrl).openConnection() as java.net.HttpURLConnection
                applyReferer(conn, uriOrUrl)
                conn.connectTimeout = 6_000
                conn.readTimeout = 10_000
                val bytes = conn.inputStream.use { it.readBytes() }
                conn.disconnect()
                decodeScaled(bytes, 512)
            }
        }.getOrNull()
    }

    /** 记下每个键有没有拿到可用地址，供设置页「检测」显示诊断。 */
    private fun record(key: String, url: String?) {
        val cur = Prefs.coverMap
        val o = runCatching { org.json.JSONObject(cur.ifBlank { "{}" }) }.getOrDefault(org.json.JSONObject())
        o.put(key, url ?: "")
        if (o.length() > 400) {
            // 简单限长，丢掉最早写入的键，避免 SharedPreferences 无限膨胀
            val it = o.keys()
            var gone = 0
            while (o.length() > 400 && it.hasNext() && gone < 200) { it.next(); it.remove(); gone++ }
        }
        Prefs.coverMap = o.toString()
    }

    /** 存的是 "kind|url"，把类型单独取出来，供界面区分画面与头像 */
    fun kind(ctx: Context, key: String): String {
        val o = runCatching { org.json.JSONObject(Prefs.coverMap.ifBlank { "{}" }) }
            .getOrDefault(org.json.JSONObject())
        val raw = o.optString(key, "")
        if (raw.isBlank()) return "none"
        return raw.substringBefore("|", "video")
    }

    /** none=解析阶段没找到封面字段；bad=有字段但不是可用地址；ok=已抓到地址 */
    fun status(ctx: Context, key: String): String {
        val o = runCatching { org.json.JSONObject(Prefs.coverMap.ifBlank { "{}" }) }
            .getOrDefault(org.json.JSONObject())
        if (!o.has(key)) return "none"
        val v = o.optString(key)
        // 存的是 "kind|url"，只有竖线后为空才算没拿到可用地址
        if (v.isBlank() || v.substringAfter("|", "").isBlank()) return "none"
        return if (localUri(ctx, key) != null) "ok" else "bad"
    }

    fun label(ctx: Context, key: String): String = when (status(ctx, key)) {
        "ok" -> if (kind(ctx, key) == "avatar") "封面已就绪（作者头像兜底）" else "封面已就绪（视频画面）"
        "bad" -> if (kind(ctx, key) == "avatar") "头像地址已取到但下载失败" else "封面地址已取到但下载失败"
        else -> "源未提供封面字段"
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
}

/**
 * 给 Media3 用的封面加载器。
 *
 * 为什么不直接用 SimpleBitmapLoader：它只走 HttpURLConnection，读不了我们存的 file:// 本地封面。
 * 这里 file:// 走本地解码，其余交给内部一份极简 HTTP 读取。
 *
 * 注意返回值类型是 ListenableFuture，而依赖树里只有 guava 的**空壳** listenablefuture:1.0
 * （只有接口、没有 SettableFuture 实现类），所以自己实现一个最小可用的 future，
 * 避免"编译能过、运行时 ClassNotFound"。
 */
class CoverBitmapLoader(private val ctx: Context) : BitmapLoader {

    override fun supportsMimeType(mimeType: String): Boolean =
        mimeType.startsWith("image/")

    override fun decodeBitmap(data: ByteArray): com.google.common.util.concurrent.ListenableFuture<Bitmap> {
        val f = BitmapFuture()
        val bmp = runCatching { BitmapFactory.decodeByteArray(data, 0, data.size) }.getOrNull()
        if (bmp != null) f.set(bmp) else f.setException(IllegalArgumentException("无法解码图片"))
        return f
    }

    override fun loadBitmap(uri: Uri): com.google.common.util.concurrent.ListenableFuture<Bitmap> {
        val f = BitmapFuture()
        Thread {
            try {
                val bmp = if (uri.scheme == "file") {
                    BitmapFactory.decodeFile(uri.path)
                } else {
                    val conn = java.net.URL(uri.toString()).openConnection() as java.net.HttpURLConnection
                    conn.connectTimeout = 8_000
                    conn.readTimeout = 12_000
                    val bytes = conn.inputStream.use { it.readBytes() }
                    conn.disconnect()
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                }
                if (bmp != null) f.set(bmp) else f.setException(IllegalArgumentException("封面读取失败: $uri"))
            } catch (e: Exception) {
                f.setException(e)
            }
        }.start()
        return f
    }

    /** 极简 ListenableFuture 实现：只需满足 Media3 的用法（get / isDone / addListener）。 */
    private class BitmapFuture : com.google.common.util.concurrent.ListenableFuture<Bitmap> {
        private val lock = Any()
        private var value: Bitmap? = null
        private var error: Throwable? = null
        private var done = false
        private var cancelled = false
        private val listeners = ArrayList<Pair<Runnable, Executor>>()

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

        override fun addListener(listener: Runnable, executor: Executor) = synchronized(lock) {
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
                if (cancelled) throw CancellationException()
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
