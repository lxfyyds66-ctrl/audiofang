package com.audiofang.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * 应用内检查并安装新版本。
 *
 * 流程：查 GitHub Releases 的 latest → 比版本号 → 下载到 cacheDir/update/ →
 * 边下边算 SHA-256 并与发布资产元数据里的 digest 比对 → 通过 FileProvider 拉起系统安装页。
 *
 * 三条刻意的设计：
 * 1) 校验不过就删文件、绝不拉起安装。要注意信任边界：digest 和 APK 都来自 GitHub 同一渠道，
 *    它能挡住截断与错包，挡不住渠道本身被篡改；最终身份保证仍是包内签名（安装时系统会展示）。
 * 2) Releases API 不暴露 versionCode，所以按 tag 里的点分版本号比大小，比 versionCode 弱一点
 *    但对本项目足够（发版规则要求 tag 必须等于 versionName，CI 里有这道防呆校验）。
 * 3) 匿名调用 GitHub API 限流 60 次/小时/IP，撞上了给明确文案，不静默失败。
 */
object UpdateManager {
    private const val API =
        "https://api.github.com/repos/lxfyyds66-ctrl/audiofang/releases/latest"
    private const val UA = "AudioFang-Updater"

    data class Info(
        val tag: String,          // 形如 v1.5.4
        val version: String,      // 形如 1.5.4
        val apkUrl: String,
        val apkSize: Long,
        val sha256: String?       // 发布资产 digest，形如 sha256:xxx
    )

    sealed class Check {
        object UpToDate : Check()
        data class Newer(val info: Info) : Check()
        data class Failed(val message: String) : Check()
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun currentVersion(ctx: Context): String = runCatching {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        pi.versionName ?: "0"
    }.getOrDefault("0")

    /** 必须在 IO 线程调用。 */
    fun check(ctx: Context): Check {
        return try {
            val req = Request.Builder().url(API)
                .header("User-Agent", UA)
                .header("Accept", "application/vnd.github+json")
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.code == 403 || resp.code == 429) {
                    return Check.Failed("检查过于频繁（GitHub 匿名接口限流），稍后再试或到发布页查看")
                }
                if (!resp.isSuccessful) {
                    return Check.Failed("检查失败：HTTP " + resp.code)
                }
                val json = org.json.JSONObject(resp.body?.string() ?: return Check.Failed("空响应"))
                val tag = json.optString("tag_name")
                if (tag.isBlank()) return Check.Failed("响应里没有 tag_name")
                val assets = json.optJSONArray("assets")
                if (assets == null || assets.length() == 0) return Check.Failed("该版本没有可安装的资产")
                var url = ""
                var size = 0L
                var digest: String? = null
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val n = a.optString("name")
                    if (n.endsWith(".apk")) {
                        url = a.optString("browser_download_url")
                        size = a.optLong("size")
                        digest = a.optString("digest", "").ifBlank { null }
                        break
                    }
                }
                if (url.isBlank()) return Check.Failed("没找到 apk 资产")
                val ver = tag.removePrefix("v")
                val info = Info(tag, ver, url, size, digest)
                if (compare(ver, currentVersion(ctx)) > 0) Check.Newer(info) else Check.UpToDate
            }
        } catch (e: Exception) {
            Check.Failed("检查失败：" + (e.message ?: "网络异常"))
        }
    }

    /** 点分数字比较，缺位按 0 处理；非数字段按 0 兜底，不抛异常。 */
    fun compare(a: String, b: String): Int {
        val pa = a.split('.').map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val pb = b.split('.').map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return x - y
        }
        return 0
    }

    /**
     * 下载并校验。onProgress 回 0~100。返回已校验通过的文件；任何失败都清理临时文件并返回 null。
     * 必须在 IO 线程调用。
     */
    fun download(ctx: Context, info: Info, onProgress: (Int) -> Unit): Pair<File?, String?> {
        val dir = File(ctx.cacheDir, "update").apply { mkdirs() }
        val out = File(dir, "audiofang-" + info.tag + "-arm64.apk")
        runCatching { out.delete() }
        val md = MessageDigest.getInstance("SHA-256")
        return try {
            val req = Request.Builder().url(info.apkUrl).header("User-Agent", UA).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return Pair(null, "下载失败：HTTP " + resp.code)
                val body = resp.body ?: return Pair(null, "下载失败：空响应")
                var total = info.apkSize
                if (total <= 0) total = body.contentLength()
                body.byteStream().use { ins ->
                    out.outputStream().use { os ->
                        val buf = ByteArray(256 * 1024)
                        var got = 0L
                        while (true) {
                            val n = ins.read(buf)
                            if (n <= 0) break
                            os.write(buf, 0, n)
                            md.update(buf, 0, n)
                            got += n
                            if (total > 0) onProgress(((got * 100) / total).toInt().coerceAtMost(100))
                        }
                        os.flush()
                    }
                }
            }
            val actual = md.digest().joinToString("") { "%02x".format(it) }
            val expect = info.sha256?.substringAfter(':', "")?.lowercase()?.ifBlank { null }
            if (expect != null && expect != actual) {
                runCatching { out.delete() }
                return Pair(null, "SHA-256 校验不通过，已删除下载文件")
            }
            if (info.sha256 == null) {
                // 没有 digest 字段时不阻断，但把实际值回传给界面，让用户自己核对发布页
                return Pair(out, "发布资产未提供 digest，实际 SHA-256：" + actual.take(16) + "…")
            }
            Pair(out, null)
        } catch (e: Exception) {
            runCatching { out.delete() }
            Pair(null, "下载失败：" + (e.message ?: "网络异常"))
        }
    }

    /** 是否已经授予「安装未知应用」。Android 8+ 才有这个概念，本项目 minSdk 29 直接查。 */
    fun canInstall(ctx: Context): Boolean = runCatching {
        ctx.packageManager.canRequestPackageInstalls()
    }.getOrDefault(false)

    fun installPermissionIntent(ctx: Context): Intent = Intent(
        android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
        Uri.parse("package:" + ctx.packageName)
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** 拉起系统安装页。FileProvider 只暴露 cacheDir/update/ 这一个目录。 */
    fun installIntent(ctx: Context, file: File): Intent {
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", file)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /** 清掉旧的安装包，避免 cacheDir 越攒越大。 */
    fun cleanOld(ctx: Context, keep: File?) {
        val dir = File(ctx.cacheDir, "update")
        dir.listFiles()?.forEach { if (it != keep) runCatching { it.delete() } }
    }

    fun buildLabel(ctx: Context): String = "v" + currentVersion(ctx) +
            "（versionCode " + runCatching {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else 0L
    }.getOrDefault(0L) + "）"
}
