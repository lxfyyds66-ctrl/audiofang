package com.audiofang.app

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import kotlin.math.roundToInt

object Downloader {
    const val REL_ROOT = "Download/音频坊/B站"

    private val BAD = Regex("[\\\\/:*?\"<>|\\x00-\\x1f]")
    private val TRACK_NAMES = mapOf(
        30216 to "AAC 64K", 30232 to "AAC 132K", 30280 to "AAC 192K",
        30250 to "杜比全景声", 30251 to "Hi-Res 无损"
    )

    fun trackName(id: Int) = TRACK_NAMES[id] ?: "id $id"

    fun fmt(n: Double): String {
        var v = n
        val units = listOf("B", "K", "M", "G")
        var i = 0
        while (v >= 1024 && i < 3) { v /= 1024; i++ }
        return if (i == 0) "${v.roundToInt()}B" else String.format("%.1f%s", v, units[i])
    }

    fun mimeOf(ext: String) = when (ext) {
        "flac" -> "audio/flac"
        else -> "audio/mp4"
    }

    fun safeName(title: String, maxBytes: Int = 180): String {
        val cleaned = BAD.replace(title, "_").trim()
        if (cleaned.isEmpty()) return "视频"
        var s = cleaned
        while (s.isNotEmpty() && s.toByteArray(Charsets.UTF_8).size > maxBytes) s = s.dropLast(1)
        return s.trim().ifEmpty { "视频" }
    }

    /** 跨所有子目录查找是否已下载过。 */
    /**
     * 是否已下载过。
     * 主判据是持久化的 平台:ID 记录（精确身份，与文件名无关）。
     * 兼容判据只按 ID 令牌匹配旧版本文件名（旧名里带 [ID] / _[ID]），
     * 绝不用标题前缀判断——否则"同名不同视频"会被误判为已下载而跳过。
     */
    fun alreadyDone(key: String, idToken: String, existing: List<String>): Boolean {
        if (Prefs.isDone(key)) return true
        if (idToken.isBlank()) return false
        return existing.any { it.contains("[$idToken]") }
    }

    fun existingNames(ctx: Context, relRoot: String): List<String> {
        val names = mutableListOf<String>()
        val c = ctx.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
            arrayOf("$relRoot%"), null
        )
        c?.use { while (it.moveToNext()) names += it.getString(0) ?: "" }
        return names
    }

    /** 多地址流式下载，支持 Range 断点续传；403/404 自动换备用地址。返回 (是否成功, 原因)。 */
    fun downloadStream(
        urls: List<String>,
        raw: File,
        ua: String,
        referer: String,
        cookie: String,
        cancelled: () -> Boolean,
        onProgress: (Long, Long, Double) -> Unit
    ): Pair<Boolean, String> {
        val ordered = urls.filter { it.isNotBlank() }.distinct()
            .sortedBy { (if ("akamaized" in it) 1 else 0) + (if ("mcdn" in it) 1 else 0) }
        var lastErr = "无可用地址"
        for (url in ordered) {
            for (attempt in 0 until 3) {
                if (cancelled()) return Pair(false, "已中断")
                val have = if (raw.exists()) raw.length() else 0L
                val rb = Request.Builder().url(url)
                    .header("User-Agent", ua)
                    .header("Referer", referer)
                if (cookie.isNotBlank()) rb.header("Cookie", cookie.filter { !it.isISOControl() })
                if (have > 0) rb.header("Range", "bytes=$have-")
                val resp = try { BiliApi.client.newCall(rb.build()).execute() } catch (_: Exception) { null }
                if (resp == null) { lastErr = "连接失败"; Thread.sleep(1500); continue }
                var switchUrl = false
                resp.use { r ->
                    if (r.code == 416) {
                        val size = (r.header("Content-Range") ?: "").substringAfterLast("/").toLongOrNull() ?: -1L
                        if (size == have) return Pair(true, "完成")
                        raw.delete()
                        lastErr = "续传对不上，已重来"
                        return@use
                    }
                    if (r.code == 403 || r.code == 404) {
                        lastErr = "HTTP ${r.code}"
                        switchUrl = true
                        return@use
                    }
                    if (!r.isSuccessful) { lastErr = "HTTP ${r.code}"; Thread.sleep(1500); return@use }
                    val cr = r.header("Content-Range") ?: ""
                    val clen = r.header("Content-Length")?.toLongOrNull() ?: 0L
                    val append = have > 0 && r.code == 206 && "/" in cr
                    val total = if (append) (cr.substringAfterLast("/").toLongOrNull() ?: (have + clen)) else clen
                    var got = if (append) have else 0L
                    if (!append && raw.exists()) raw.delete()
                    var tMark = System.currentTimeMillis()
                    var bMark = got
                    try {
                        FileOutputStream(raw, append).use { fos ->
                            val ins = r.body!!.byteStream()
                            val buf = ByteArray(256 * 1024)
                            while (true) {
                                if (cancelled()) return Pair(false, "已中断")
                                val n = ins.read(buf)
                                if (n < 0) break
                                fos.write(buf, 0, n)
                                got += n
                                val now = System.currentTimeMillis()
                                if (now - tMark >= 1000) {
                                    onProgress(got, total, (got - bMark) * 1000.0 / (now - tMark))
                                    tMark = now
                                    bMark = got
                                }
                            }
                        }
                        if (total <= 0 || got >= total) return Pair(true, "完成")
                        lastErr = "连接中断"
                    } catch (_: Exception) {
                        lastErr = "连接中断（已下载的部分保留）"
                    }
                }
                if (switchUrl) break
                Thread.sleep(1500)
            }
        }
        return Pair(false, lastErr)
    }

    /**
     * 多连接分片下载：对支持 Range 的地址并行提速（6连接约等于单连接的N倍），
     * 每个分片独立断点续传，不支持 Range 的地址自动回退单流。必须在 IO 线程调用。
     */
    fun downloadParallel(
        url: String,
        raw: File,
        connections: Int,
        ua: String,
        referer: String,
        cookie: String,
        cancelled: () -> Boolean,
        onProgress: (Long, Long, Double) -> Unit,
        onMerge: (Int) -> Unit = {}
    ): Pair<Boolean, String> {
        val rb = Request.Builder().url(url)
            .header("User-Agent", ua).header("Referer", referer)
            .header("Range", "bytes=0-0")
        if (cookie.isNotBlank()) rb.header("Cookie", cookie.filter { !it.isISOControl() })
        val probe = try { BiliApi.client.newCall(rb.build()).execute() } catch (_: Exception) { null }
        if (probe == null) return Pair(false, "连接失败")
        var total = -1L
        var rangeOk = false
        probe.use { r ->
            val cr = r.header("Content-Range") ?: ""
            if (r.code == 206 && "/" in cr) {
                rangeOk = true
                total = cr.substringAfterLast("/").toLongOrNull() ?: -1L
            }
        }
        if (!rangeOk || total <= 0) {
            return downloadStream(listOf(url), raw, ua, referer, cookie, cancelled, onProgress)
        }
        val n = connections.coerceIn(2, 16)
        val segSize = total / n
        val bounds = (0 until n).map { i ->
            val s = i * segSize
            val e = if (i == n - 1) total - 1 else (s + segSize - 1)
            Triple(s, e, File(raw.parentFile, raw.name + ".p$i"))
        }
        val lock = Object()
        val tMark = arrayOf(System.currentTimeMillis())
        val bMark = arrayOf(bounds.sumOf { (s, e, f) -> if (f.exists()) f.length().coerceAtMost(e - s + 1) else 0L })
        fun aggProgress() {
            synchronized(lock) {
                val got = bounds.sumOf { (s, e, f) -> if (f.exists()) f.length() else 0L }
                val now = System.currentTimeMillis()
                if (now - tMark[0] >= 800) {
                    val spd = (got - bMark[0]) * 1000.0 / maxOf(now - tMark[0], 1)
                    onProgress(got, total, spd)
                    tMark[0] = now
                    bMark[0] = got
                }
            }
        }
        val pool = java.util.concurrent.Executors.newFixedThreadPool(n)
        val futures = bounds.mapIndexed { i, (s, e, f) ->
            pool.submit {
                var attempt = 0
                while (!cancelled() && f.length() < (e - s + 1) && attempt < 8) {
                    attempt++
                    val have = f.length()
                    val start = s + have
                    val segRb = Request.Builder().url(url)
                        .header("User-Agent", ua).header("Referer", referer)
                        .header("Range", "bytes=$start-$e")
                    if (cookie.isNotBlank()) segRb.header("Cookie", cookie.filter { !it.isISOControl() })
                    val resp = try { BiliApi.client.newCall(segRb.build()).execute() } catch (_: Exception) { null }
                    if (resp == null) { Thread.sleep(1500); continue }
                    var okRead = false
                    try {
                        if (resp.code == 206) {
                            FileOutputStream(f, true).use { fos ->
                                val ins = resp.body!!.byteStream()
                                val buf = ByteArray(256 * 1024)
                                while (!cancelled()) {
                                    val nRead = ins.read(buf)
                                    if (nRead < 0) break
                                    val room = (e - s + 1 - f.length()).toInt()
                                    if (room <= 0) break
                                    val w = minOf(nRead, room)
                                    fos.write(buf, 0, w)
                                    aggProgress()
                                }
                                okRead = true
                            }
                        } else {
                            Thread.sleep(1500)
                        }
                    } finally {
                        try { resp.close() } catch (_: Exception) {}
                    }
                    if (!okRead) continue
                }
            }
        }
        futures.forEach { try { it.get() } catch (_: Exception) {} }
        pool.shutdown()
        if (cancelled()) return Pair(false, "已中断")
        val expected = bounds.map { (s, e, _) -> e - s + 1 }
        val actual = bounds.map { (_, _, f) -> if (f.exists()) f.length() else 0L }
        if (actual != expected) {
            // 并行下载不完整，回退到单连接重试
            bounds.forEach { (_, _, f) -> f.delete() }
            return downloadStream(listOf(url), raw, ua, referer, cookie, cancelled, onProgress)
        }
        // 合并阶段：逐分片写入并回报进度，避免大文件在尾部出现进度条冻结
        val grand = expected.sum()
        var moved = 0L
        FileOutputStream(raw).use { out ->
            bounds.forEach { (_, _, f) ->
                f.inputStream().use { ins ->
                    val buf = ByteArray(1024 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        moved += n
                        if (grand > 0) onMerge(((moved * 100) / grand).toInt())
                    }
                }
            }
        }
        bounds.forEach { (_, _, f) -> f.delete() }
        return Pair(true, "完成")
    }

    /** 无损封装：原样拷贝音轨，不转码。路径由调用方保证不含空格。 */
    /**
     * 无损换容器：只重包装，不重新编码（-c:a copy），音频字节保持不变。
     * 用于把 YouTube 的 opus-in-WebM 换成音乐 App 认得的 .opus(Ogg)。
     */
    fun remuxAudio(src: File, target: File): Boolean {
        val session = FFmpegKit.execute(
            "-y -i ${src.absolutePath} -map 0:a:0 -map_metadata 0 -c:a copy ${target.absolutePath}"
        )
        return ReturnCode.isSuccess(session.returnCode)
    }

    fun mux(raw: File, target: File): Boolean {
        val session = FFmpegKit.execute("-y -i ${raw.absolutePath} -vn -map 0:a:0 -c:a copy ${target.absolutePath}")
        return ReturnCode.isSuccess(session.returnCode)
    }

    fun saveToLibrary(ctx: Context, file: File, displayName: String, mime: String, relDir: String, onProgress: (Int) -> Unit = {}): String? {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
        }
        val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        try {
            val size = file.length()
            ctx.contentResolver.openOutputStream(uri)?.use { os ->
                file.inputStream().use { ins ->
                    val buf = ByteArray(256 * 1024)
                    var sent = 0L
                    while (true) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        os.write(buf, 0, n)
                        sent += n
                        if (size > 0) onProgress(((sent * 100) / size).toInt())
                    }
                }
            } ?: return null
        } catch (_: Exception) {
            try { ctx.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
            return null
        }
        return displayName
    }

    /**
     * 跑一个 B站任务（含所有选中的分P）。update(taskId, label, status, progress, detail)。
     * 返回成功数；被中断时提前返回。必须在 IO 线程调用。
     */
    fun runBiliJob(
        ctx: Context,
        job: JobSpec.Bili,
        cancelled: () -> Boolean,
        update: (String, String, String, Int, String) -> Unit
    ): Int {
        val existing = existingNames(ctx, REL_ROOT)
        var ok = 0
        val multi = job.pages.size > 1
        val pad = job.pages.size.toString().length
        val cache = File(ctx.cacheDir, "audio").apply { mkdirs() }

        for (p in job.chosen) {
            if (cancelled()) return ok
            val page = job.pages[p - 1]
            val batch = job.chosen.size > 1
            val stem = if (batch) {
                safeName("P${p.toString().padStart(pad, '0')} ${page.part}")
            } else {
                safeName(job.title + (if (multi) " P$p" else ""))
            }
            val relDir = if (batch) "$REL_ROOT/${safeName(job.title)}" else REL_ROOT
            val taskId = "${job.bvid}-P$p"

            if (alreadyDone("bl:" + job.bvid + ":" + page.cid, job.bvid, existing)) {
                update(taskId, stem, "跳过", 100, "已存在，跳过")
                continue
            }

            update(taskId, stem, "取音轨", 0, "")
            val tracks = try {
                BiliApi.playurl(job.bvid, page.cid)
            } catch (e: Exception) {
                update(taskId, stem, "失败", 0, e.message ?: "取音轨失败")
                continue
            }
            if (tracks.isEmpty()) {
                update(taskId, stem, "失败", 0, "没有拿到音轨（可能是付费/受限内容或很老的视频）")
                continue
            }

            var done = false
            var msg = ""
            // 前两条音轨依次尝试：flac 优先，其次最高码率 AAC
            for (track in tracks.take(2)) {
                if (cancelled()) { update(taskId, stem, "已中断", 0, "已中断，已下载的部分保留"); return ok }
                update(taskId, stem, "下载中", 0, "${trackName(track.id)} ${track.codec}")
                val raw = File(cache, "${job.bvid}_${page.cid}_${track.id}.raw")
                val (okDl, why) = downloadStream(
                    listOf(track.baseUrl) + track.backupUrls, raw,
                    BiliApi.UA, BiliApi.REFERER, BiliApi.cookie(), cancelled
                ) { got, total, spd ->
                    val pct = if (total > 0) (got * 100.0 / total).roundToInt() else 0
                    update(taskId, stem, "下载中", pct, "${fmt(got.toDouble())}/${fmt(total.toDouble())} ${fmt(spd)}/s")
                }
                if (!okDl) {
                    msg = why
                    if (why == "已中断") { update(taskId, stem, "已中断", 0, "已中断，已下载的部分保留"); return ok }
                    continue
                }
                update(taskId, stem, "封装中", 100, "无损封装中（不转码）")
                val ext = track.kind
                val target = File(cache, "${job.bvid}_${page.cid}_${track.id}.$ext")
                if (!mux(raw, target)) {
                    raw.delete()
                    msg = "封装失败（该音轨无法直接拷贝）"
                    continue
                }
                raw.delete()
                update(taskId, stem, "入库", 100, "写入下载目录")
                val saved = saveToLibrary(ctx, target, "$stem.$ext", mimeOf(ext), relDir)
                if (saved != null) Prefs.markDone("bl:" + job.bvid + ":" + page.cid)
                // 封面失败不影响下载结果，save 内部已 runCatching
                // 键必须与入库显示名同源：saveToLibrary 内部用 safeName(stem)，
                // 播放时又按 stripExt(显示名) 反查。这里传原始 stem，含
                // / : " * ? 等字符的 B站标题就永远查不到封面（抖音/油管因传参前
                // 已 safeName 才碰巧对上）—— 这正是 B站没封面、其它平台有的原因。
                if (saved != null && job.pic.isNotBlank())
                    CoverStore.save(ctx, CoverStore.keyFor(AudioLibrary.BILI,
                        saved.substringBeforeLast(".")), job.pic)
                target.delete()
                if (saved == null) { msg = "写入下载目录失败"; continue }
                update(taskId, stem, "完成", 100, "已保存到 $relDir/$saved")
                done = true
                ok++
                break
            }
            if (!done && msg != "已中断") {
                update(taskId, stem, "失败", 0, msg)
            }
            if (p != job.chosen.last()) Thread.sleep(2000)
        }
        return ok
    }
}
