package com.audiofang.app

import android.content.Context
import android.util.Log
import com.yausername.ffmpeg.FFmpeg
import com.yausername.aria2c.Aria2c
import com.arthenica.ffmpegkit.FFprobeKit
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File

object YoutubeClient {
    private const val TAG = "YoutubeClient"
    const val REL_ROOT = "Download/音频坊/YouTube"
    private const val WEB_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
    private var initialized = false
    
    var lastError: String? = null
    
    fun init(ctx: Context): Boolean {
        if (initialized) return true
        return try {
            YoutubeDL.getInstance().init(ctx.applicationContext)
            // FFmpeg 供音频提取/封装使用；Aria2c 供多线程下载。缺失时仅告警不阻断
            try { FFmpeg.getInstance().init(ctx.applicationContext) } catch (e: Exception) { Log.w(TAG, "FFmpeg init: ${e.message}") }
            try { Aria2c.getInstance().init(ctx.applicationContext) } catch (e: Exception) { Log.w(TAG, "Aria2c init: ${e.message}") }
            val ver = try { YoutubeDL.getInstance().version(ctx.applicationContext) } catch (_: Exception) { "?" }
            initialized = true
            Log.i(TAG, "yt-dlp initialized, version: $ver")
            lastError = null
            true
        } catch (e: Exception) {
            Log.e(TAG, "yt-dlp init failed", e)
            // 收集完整异常链
            val sb = StringBuilder()
            var cause: Throwable? = e
            while (cause != null) {
                sb.append("${cause.javaClass.simpleName}: ${cause.message}\n")
                cause = cause.cause
            }
            lastError = sb.toString().trim()
            false
        }
    }
    
    fun isAvailable(ctx: Context): Boolean {
        return try {
            if (!initialized) init(ctx)
            initialized
        } catch (e: Exception) { false }
    }
    
    data class VideoInfo(
        val id: String, val title: String, val duration: Long,
        val uploader: String?, val webpageUrl: String,
        val audioUrl: String? = null,
        val audioExt: String = "m4a",
        val audioSize: Long = 0L,
        val audioFmt: String = "",
        val audioCodec: String = "",
        val thumbnail: String = "",
        val success: Boolean, val error: String?
    )
    
    fun getVideoInfo(ctx: Context, url: String): VideoInfo {
        if (!init(ctx)) return VideoInfo(id = "", title = "", duration = 0, uploader = null, webpageUrl = url, success = false, error = "yt-dlp 初始化失败")
        return try {
            val request = YoutubeDLRequest(url)
            request.addOption("--dump-single-json")
            request.addOption("--no-playlist")
            // 注意：这里绝不能加 -f bestaudio —— 它会让 yt-dlp 把 formats 数组裁剪成
            // 只剩一条，bestAudio 就无从比较 opus 与 m4a，导致选错格式、扩展名也对不上。
            // 提速靠的是跳过逐格式可用性探测与字幕抓取，而不是裁剪格式列表。
            request.addOption("--no-check-formats")
            request.addOption("--extractor-args", "youtube:skip=translated_subs,auto_captions")
            // --simulate 只解析不下载，省掉一次完整拉流；--no-warnings 减少输出噪音
            request.addOption("--simulate")
            request.addOption("--no-warnings")
            request.addOption("--no-progress")
            request.addOption("-R", "1")
            request.addOption("--socket-timeout", "10")
            addCookie(ctx, request)
            val outputBuilder = StringBuilder()
            YoutubeDL.getInstance().execute(request) { _, _, line ->
                outputBuilder.append(line)
            }
            val json = org.json.JSONObject(outputBuilder.toString())
            // 从 formats 里挑码率最高的纯音频轨，拿到可直接下载的直链
            val best = bestAudio(json)
            VideoInfo(
                id = json.optString("id", ""),
                title = json.optString("title", ""),
                duration = json.optLong("duration", 0),
                uploader = json.optString("uploader", "").ifBlank { null },
                webpageUrl = json.optString("webpage_url", url),
                audioUrl = best?.url,
                audioExt = best?.ext ?: "m4a",
                audioSize = best?.size ?: 0L,
                audioFmt = best?.fmtId ?: "",
                audioCodec = best?.codec ?: "",
                thumbnail = json.optString("thumbnail", json.optString("image", "")).ifBlank {
                        // 元数据没给缩略图时按视频 ID 直接推，i.ytimg.com 不依赖解析结果
                        val vid0 = json.optString("id", "")
                        if (Regex("[A-Za-z0-9_-]{11}").matches(vid0))
                            "https://i.ytimg.com/vi/$vid0/hqdefault.jpg" else ""
                    },
                success = true, error = null
            )
        } catch (e: Exception) {
            Log.e(TAG, "getVideoInfo failed", e)
            VideoInfo(id = "", title = "", duration = 0, uploader = null, webpageUrl = url, success = false, error = errText(e.message))
        }
    }
    
    private data class AudioPick(
        val url: String, val ext: String, val size: Long,
        val fmtId: String, val codec: String
    )

    /** 挑出质量最好的「纯音频」轨。全程不转码，所以扩展名必须与该格式一致。 */
    private fun bestAudio(json: org.json.JSONObject): AudioPick? {
        val fmts = json.optJSONArray("formats") ?: return null
        var pick: AudioPick? = null
        var bestScore = -1L
        for (i in 0 until fmts.length()) {
            val f = fmts.optJSONObject(i) ?: continue
            // Android 的 org.json 会把 JSON null 读成字符串 "null"，必须一并排除，
            // 否则纯音轨会被误判为带画面而全部跳过，进而掉进回退路径。
            val v = f.optString("vcodec", "none")
            if (v.isNotBlank() && v != "none" && v != "null") continue   // 带画面的一律排除
            val ac = f.optString("acodec", "none")
            if (ac.isBlank() || ac == "none" || ac == "null") continue    // 无声轨的排除
            val u = f.optString("url", "")
            if (u.isBlank() || !u.startsWith("http")) continue
            val tbr = if (f.has("tbr") && !f.isNull("tbr")) f.optDouble("tbr", 0.0) else 0.0
            val abr = if (f.has("abr") && !f.isNull("abr")) f.optDouble("abr", 0.0) else 0.0
            val kbps = maxOf(tbr, abr).toLong()
            val bonus = if (ac.contains("opus")) 1L else 0L        // 同码率优先 opus
            val score = kbps * 4 + bonus
            if (score > bestScore) {
                bestScore = score
                val realExt = f.optString("ext", "").ifBlank { if (ac.contains("opus")) "webm" else "m4a" }
                val sz = if (f.has("filesize")) f.optLong("filesize") else f.optLong("filesize_approx", 0L)
                pick = AudioPick(u, realExt, sz, f.optString("format_id", ""), ac)
            }
        }
        return pick
    }

    data class PlaylistInfo(
        val title: String, val entries: List<Pair<String, String>>,
        val success: Boolean, val error: String?
    )
    
    fun getPlaylistInfo(ctx: Context, url: String): PlaylistInfo {
        if (!init(ctx)) return PlaylistInfo("", emptyList(), false, "yt-dlp 初始化失败")
        return try {
            val request = YoutubeDLRequest(url)
            request.addOption("--flat-playlist")
            request.addOption("--dump-single-json")
            addCookie(ctx, request)
            val outputBuilder = StringBuilder()
            YoutubeDL.getInstance().execute(request) { _, _, line ->
                outputBuilder.append(line)
            }
            val json = org.json.JSONObject(outputBuilder.toString())
            val title = json.optString("title", "")
            val entries = mutableListOf<Pair<String, String>>()
            val entriesArr = json.optJSONArray("entries")
            if (entriesArr != null) {
                for (i in 0 until entriesArr.length()) {
                    try {
                        val entry: org.json.JSONObject = entriesArr.optJSONObject(i) ?: continue
                        val eUrl = entry.optString("url", "").ifBlank { entry.optString("webpage_url", "") }
                        val eTitle = entry.optString("title", "")
                        if (eUrl.isNotBlank()) entries.add(eUrl to eTitle)
                    } catch (_: Exception) {}
                }
            }
            PlaylistInfo(title, entries, true, null)
        } catch (e: Exception) {
            Log.e(TAG, "getPlaylistInfo failed", e)
            PlaylistInfo("", emptyList(), false, errText(e.message))
        }
    }
    
    fun runYoutubeJob(
        ctx: Context, job: JobSpec.Youtube,
        cancelled: () -> Boolean,
        update: (String, String, String, Int, String) -> Unit
    ): Int {
        if (!init(ctx)) { update("yt-init", "YouTube", "失败", 0, "yt-dlp 初始化失败: ${lastError ?: "未知错误"}"); return 0 }
        var ok = 0
        val relDir = if (job.items.size > 1 && job.folder != null) "$REL_ROOT/${Downloader.safeName(job.folder)}" else REL_ROOT
        val existing = Downloader.existingNames(ctx, REL_ROOT)
        val cache = File(ctx.cacheDir, "audio").apply { mkdirs() }

        // 流水线：提前解析后续条目，把 yt-dlp 冷启动与解析耗时藏进当前条的下载时间里。
        // 只重叠「解析」，不重叠「下载」——并发下载会互相抢带宽反而更慢。
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        val futs = ArrayList<java.util.concurrent.Future<VideoInfo>?>()
        job.items.indices.forEach { futs.add(null) }
        fun ensure(i: Int) {
            if (i < job.items.size && futs[i] == null) {
                futs[i] = pool.submit<VideoInfo> { getVideoInfo(ctx, job.items[i]) }
            }
        }
        ensure(0); ensure(1)

        try {
            for ((idx, url) in job.items.withIndex()) {
                if (cancelled()) break
                if (idx > 0) Thread.sleep(400)
                val taskId = "yt-$idx"
                val ready = futs[idx]?.isDone == true
                update(taskId, url, "解析中", 0, if (ready) "解析已就绪（后台预取）" else "")

                val info = try {
                    futs[idx]?.get() ?: getVideoInfo(ctx, url)
                } catch (e: Exception) {
                    getVideoInfo(ctx, url)
                }
                ensure(idx + 2)

                if (!info.success) { update(taskId, url, "失败", 0, info.error ?: "解析失败"); continue }
                val title = Downloader.safeName(info.title)
                val vid = info.id
                if (Downloader.alreadyDone("yt:" + vid, vid, existing)) { update(taskId, title, "跳过", 100, "已存在"); continue }

                val codecTag = if (info.audioFmt.isNotBlank())
                    "音轨 " + info.audioFmt + "/" + info.audioCodec + " · 零转换"
                else "音频 · 零转换"
                update(taskId, title, "下载中", 0, codecTag)
                try {
                    var file: File? = null
                    var ext = info.audioExt
                    val direct = info.audioUrl
                    if (!direct.isNullOrBlank()) {
                        val raw = File(cache, "$vid.raw.$ext")
                        val (okDl, why) = Downloader.downloadParallel(
                            direct, raw, 16, WEB_UA, "https://www.youtube.com/",
                            cookieHeader(Prefs.ytCookie), cancelled,
                            onProgress = { got, total, spd ->
                                val pct = if (total > 0) (got * 100.0 / total).toInt() else 0
                                update(taskId, title, "下载中", pct,
                                    "${Downloader.fmt(got.toDouble())}/${Downloader.fmt(total.toDouble())} ${Downloader.fmt(spd)}/s")
                            },
                            onMerge = { mp ->
                                update(taskId, title, "合并中", 100, "合并分片 ${mp}%")
                            }
                        )
                        if (okDl) {
                            // 零转换：拿到的就是 YouTube 原始音轨，直接入库，不再修封装
                            file = raw
                        } else {
                            raw.delete()
                            if (why == "已中断") break
                            update(taskId, title, "下载中", 0, "直链并行失败(${why.take(40)})，改用引擎下载…")
                        }
                    }

                    // 回退：交给 yt-dlp 下。只用 bestaudio，绝不加 /best 与 -x ——
                    // /best 会在没有纯音轨时退化成下载整个视频，-x 会触发 ffmpeg 转码。
                    if (file == null) {
                        val request = YoutubeDLRequest(url)
                        request.addOption("-f", "bestaudio")
                        request.addOption("--concurrent-fragments", "8")
                        request.addOption("-o", File(cache, "$vid.fb.%(ext)s").absolutePath)
                        request.addOption("--no-playlist")
                        request.addOption("--no-warnings")
                        request.addOption("--newline")
                        addCookie(ctx, request)
                        YoutubeDL.getInstance().execute(request) { progress, etaInSeconds, line ->
                            val pct = (progress * 100).toInt().coerceIn(0, 100)
                            val clean = line.trim()
                            val tail = if (clean.isNotBlank() && (clean.contains("%") || clean.contains("ETA"))) clean.takeLast(70) else ""
                            val eta = if (etaInSeconds < 0) "--" else "${etaInSeconds}s"
                            update(taskId, title, "下载中", pct, if (tail.isNotBlank()) tail else "$pct% ETA $eta")
                        }
                        val outputFile = cache.listFiles()
                            ?.filter { it.name.startsWith("$vid.fb.") }
                            ?.sortedByDescending { it.lastModified() }
                            ?.firstOrNull()
                        if (outputFile == null || !outputFile.exists()) {
                            update(taskId, title, "失败", 0, "没有可用的纯音轨（引擎 ${engineVersion(ctx)}）"); continue
                        }
                        ext = outputFile.extension
                        file = outputFile
                    }

                    var out = file!!
                    // 用文件头校正扩展名，杜绝 opus 被存成 .m4a、m4a 被存成 .webm
                    val sniffed = sniffContainer(out)
                    if (sniffed != null && sniffed != ext) {
                        Log.w(TAG, "container mismatch: name=$ext actual=$sniffed, 已按实际内容命名")
                        ext = sniffed
                    }
                    // 硬校验：探测实际流类型。只要含视频画面就判定失败并丢弃，
                    // 绝不让"下成视频"的文件混进下载目录。
                    val probe = try {
                        val ss = FFprobeKit.getMediaInformation(out.absolutePath)?.mediaInformation?.streams
                        if (ss == null || ss.isEmpty()) "UNKNOWN"
                        else if (ss.any { (it.type ?: "").equals("video", true) }) "VIDEO"
                        else "AUDIO:" + (ss.firstOrNull { (it.type ?: "").equals("audio", true) }?.codec ?: "")
                    } catch (e: Exception) { "UNKNOWN" }

                    if (probe == "VIDEO") {
                        out.delete()
                        update(taskId, title, "失败", 0, "取到的流含视频画面，非纯音轨，已丢弃"); continue
                    }
                    val realCodec = if (probe.startsWith("AUDIO:")) probe.removePrefix("AUDIO:") else info.audioCodec

                    // 音乐 App 多按扩展名/容器分类，opus-in-WebM 会被当成视频而不予识别。
                    // 这里做无损换容器（-c:a copy，不重编码），把 .webm 变成 .opus(Ogg)。
                    if (ext == "webm") {
                        update(taskId, title, "封装中", 100, "无损换容器 WebM→Ogg（不转码）")
                        val ogg = File(cache, "$vid.ogg.$realCodec.opus")
                        if (Downloader.remuxAudio(out, ogg) && ogg.length() > 0) {
                            out.delete()
                            out = ogg          // 关键：必须同步换掉 out，否则后面拿已删除的文件入库
                            file = ogg
                            ext = "opus"
                        } else {
                            ogg.delete()
                            Log.w(TAG, "remux to ogg failed, keep webm")
                        }
                    }

                    val mime = mimeOfExt(ext)
                    update(taskId, title, "入库中", 100, "纯音频 " + realCodec + " · 写入下载目录 0%")
                    val saved = Downloader.saveToLibrary(ctx, out, "$title.$ext", mime, relDir,
                        onProgress = { sp -> update(taskId, title, "入库中", 100, "写入下载目录 ${sp}%") })
                    out.delete()
                    if (saved == null) { update(taskId, title, "失败", 0, "写入下载目录失败"); continue }
                    Prefs.markDone("yt:" + vid)
                    if (info.thumbnail.isNotBlank())
                        CoverStore.save(ctx, CoverStore.keyFor(AudioLibrary.YOUTUBE, title), info.thumbnail)
                    update(taskId, title, "完成", 100, "已保存到 $relDir/$saved（纯音频 " + realCodec + "）")
                    ok++
                } catch (e: Exception) {
                    Log.e(TAG, "Download failed", e)
                    update(taskId, title, "失败", 0, errText(e.message))
                }
            }
        } finally {
            pool.shutdownNow()
        }
        return ok
    }
    
    /**
     * 写入 Cookie 文件给 yt-dlp 读取。
     * 必须落在应用私有目录：Android 10+ 分区存储禁止应用写共享存储根目录（EPERM）。
     * yt-dlp 子进程与本应用同 UID，可直接读 cacheDir。
     */
    private fun addCookie(ctx: Context, request: YoutubeDLRequest) {
        val cookie = Prefs.ytCookie
        if (cookie.isBlank()) return
        val cookieFile = File(ctx.cacheDir, "yt_cookies.txt")
        if (!cookieFile.exists() || cookieFile.readText() != cookie) cookieFile.writeText(cookie)
        request.addOption("--cookies", cookieFile.absolutePath)
    }

    /**
     * 从存储的 Cookie 文本推导合法的 HTTP Cookie 头。
     * 兼容两种形态：Netscape 多行（Tab 分隔 7 字段，含 #HttpOnly_ 前缀）与单行 k=v; k=v。
     */
    fun cookieHeader(text: String): String {
        val pairs = mutableListOf<String>()
        for (raw in text.lineSequence()) {
            val l = raw.trim()
            if (l.isEmpty()) continue
            val body = if (l.startsWith("#HttpOnly_")) l.removePrefix("#HttpOnly_") else l
            if (body.startsWith("#")) continue
            val f = body.split("\t")
            if (f.size == 7) {
                val name = f[5].trim()
                if (name.isNotEmpty()) pairs += "$name=${f[6]}"
            } else if (body.contains("=")) {
                pairs += body.removeSuffix(";").trim()
            }
        }
        return pairs.joinToString("; ").replace(Regex("[\\u0000-\\u001f]"), "")
    }
    
    /**
     * 从 yt-dlp 的原始输出里提炼真正的错误。
     * 之前直接 take(100) 会把开头的 WARNING 露出来、把后面的 ERROR 截掉，导致看不到真因。
     */
    private fun errText(raw: String?, limit: Int = 320): String {
        val s = raw?.trim().orEmpty()
        if (s.isBlank()) return "未知错误"
        val lines = s.split("\n").map { it.trim() }.filter { it.isNotBlank() }
        lines.firstOrNull { it.startsWith("ERROR:") }?.let { return it.take(limit) }
        val noise = lines.filterNot {
            it.startsWith("WARNING:") || it.startsWith("It is strongly") ||
            it.startsWith("to update") || it.startsWith("yt-dlp is out of date")
        }
        return (if (noise.isEmpty()) lines else noise).joinToString(" / ").take(limit)
    }

    /** 当前内置 yt-dlp 的版本号，如 2025.11.12。 */
    fun engineVersion(ctx: Context): String = try {
        YoutubeDL.getInstance().versionName(ctx.applicationContext)?.trim().orEmpty().ifBlank { "?" }
    } catch (e: Exception) { "?" }

    /** 版本号是否已过旧（YouTube 通常几周一变，>45 天即视为偏旧）。 */
    fun isEngineStale(ctx: Context): Boolean {
        val m = Regex("(20\\d{2})\\.(\\d{1,2})(?:\\.(\\d{1,2}))?").find(engineVersion(ctx)) ?: return false
        val y = m.groupValues[1].toInt(); val mo = m.groupValues[2].toInt()
        val d = m.groupValues[3].toIntOrNull() ?: 1
        val then = java.util.Calendar.getInstance().apply { set(y, mo - 1, d) }.timeInMillis
        val days = (System.currentTimeMillis() - then) / 86_400_000L
        return days > 45
    }

    /**
     * 在线更新内置 yt-dlp 到最新版（Seal 同款能力）。
     * nightly 通道的 YouTube 适配最快，默认走它。
     */
    fun updateEngine(ctx: Context, nightly: Boolean = true): Pair<Boolean, String> {
        if (!init(ctx)) return Pair(false, lastError ?: "引擎未就绪")
        return try {
            val ch = if (nightly) YoutubeDL.UpdateChannel.NIGHTLY else YoutubeDL.UpdateChannel.STABLE
            val st = YoutubeDL.getInstance().updateYoutubeDL(ctx.applicationContext, ch)
            val v = engineVersion(ctx)
            Pair(true, if (st == YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE) "已是最新，当前 $v" else "更新完成，当前 $v")
        } catch (e: Exception) {
            Log.e(TAG, "updateEngine failed", e)
            Pair(false, errText(e.message))
        }
    }

    /**
     * 读文件头判断真实容器。防止元数据与实际内容不一致时，
     * 把 opus(webm) 存成 .m4a、或把 m4a 存成 .webm。
     */
    private fun sniffContainer(f: File): String? {
        return try {
            val head = ByteArray(16)
            java.io.FileInputStream(f).use { if (it.read(head) < 4) return null }
            when {
                head[0] == 'O'.code.toByte() && head[1] == 'g'.code.toByte() &&
                    head[2] == 'g'.code.toByte() && head[3] == 'S'.code.toByte() -> "opus"
                head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() &&
                    head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte() -> "webm"
                head.size >= 8 && head[4] == 'f'.code.toByte() && head[5] == 't'.code.toByte() &&
                    head[6] == 'y'.code.toByte() && head[7] == 'p'.code.toByte() -> "m4a"
                else -> null
            }
        } catch (e: Exception) { null }
    }

    private fun mimeOfExt(ext: String) = when (ext) {
        "opus" -> "audio/ogg"
        "ogg" -> "audio/ogg"
        "webm" -> "audio/webm"
        "mp3" -> "audio/mpeg"
        "flac" -> "audio/flac"
        else -> "audio/mp4"
    }

    enum class CookieState { MISSING, VALID, INVALID, UNKNOWN }
    
    fun checkCookie(): CookieState {
        val ck = Prefs.ytCookie
        if (ck.isBlank()) return CookieState.MISSING
        return try {
            val rb = okhttp3.Request.Builder().url("https://www.youtube.com/account")
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/130.0 Safari/537.36")
                .header("Cookie", cookieHeader(ck))
            BiliApi.client.newCall(rb.build()).execute().use { r ->
                val finalUrl = r.request.url.toString()
                when {
                    "ServiceLogin" in finalUrl || "accounts.google" in finalUrl -> CookieState.INVALID
                    r.isSuccessful -> CookieState.VALID
                    else -> CookieState.UNKNOWN
                }
            }
        } catch (_: Exception) {
            CookieState.UNKNOWN
        }
    }
    
    fun sanitizeCookie(text: String, domainFilter: String? = null): String {
        val cleaned = text.trim()
        if (cleaned.isBlank()) return ""
        if (cleaned.startsWith("[") || cleaned.startsWith("{")) {
            try {
                val arr = if (cleaned.startsWith("[")) org.json.JSONArray(cleaned)
                else org.json.JSONObject(cleaned).optJSONArray("cookies") ?: org.json.JSONArray()
                val lines = mutableListOf("# Netscape HTTP Cookie File")
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val domain = obj.optString("domain", ".youtube.com")
                    val flag = if (domain.startsWith(".")) "TRUE" else "FALSE"
                    val path = obj.optString("path", "/")
                    val secure = if (obj.optBoolean("secure", false)) "TRUE" else "FALSE"
                    val expiry = obj.optLong("expirationDate", 0)
                    val name = obj.optString("name", "")
                    val value = obj.optString("value", "")
                    if (name.isNotBlank()) lines.add("$domain\t$flag\t$path\t$secure\t$expiry\t$name\t$value")
                }
                return lines.joinToString("\n")
            } catch (_: Exception) {}
        }
        // Netscape 全文 / 纯文本：按域过滤，避免把 YouTube 的 cookie 灌进抖音槽位
        val lines = cleaned.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
        if (domainFilter == null) return cleaned
        val kept = mutableListOf<String>()
        for (l0 in lines) {
            val l = if (l0.startsWith("#HttpOnly_")) l0.removePrefix("#HttpOnly_") else l0
            if (l.startsWith("#")) { kept.add(l0); continue }
            val f = l.split("\t")
            if (f.size == 7) {
                if (f[0].contains(domainFilter, true)) kept.add(l0)
            } else {
                kept.add(l0)
            }
        }
        val onlyData = kept.none { it.split("\t").size == 7 }
        return if (kept.isEmpty() || onlyData) "" else kept.joinToString("\n")
    }
}


