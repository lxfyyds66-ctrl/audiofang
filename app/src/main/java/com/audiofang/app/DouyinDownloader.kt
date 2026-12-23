package com.audiofang.app

import android.content.Context
import android.provider.MediaStore
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.random.Random

object DouyinDownloader {
    const val REL_ROOT = "Download/音频坊/抖音"
    private val coolUntil = AtomicLong(0)

    private fun existingNames(ctx: Context): List<String> = Downloader.existingNames(ctx, REL_ROOT)

    /**
     * 跑一批抖音下载（错峰启动 + 解析被限流后全体冷却）。
     * 修正了原脚本的临时文件策略：成功即删缓存，失败保留 .part 以便续传。
     * 必须在 IO 线程调用。
     */
    fun runDouyinJob(
        ctx: Context,
        job: JobSpec.Douyin,
        cancelled: () -> Boolean,
        update: (String, String, String, Int, String) -> Unit
    ): Int {
        val relDir = if (job.items.size > 1 && job.folder != null) {
            "$REL_ROOT/${Downloader.safeName(job.folder)}"
        } else {
            REL_ROOT
        }
        val existing = existingNames(ctx)
        var ok = 0
        for ((idx, url) in job.items.withIndex()) {
            if (cancelled()) return ok
            // 解析被限流后一起歇一会儿；同时错开启动，避免并发解析请求被拒
            while (System.currentTimeMillis() < coolUntil.get() && !cancelled()) Thread.sleep(500)
            if (cancelled()) return ok
            if (idx > 0) Thread.sleep(Random.nextLong(1000, 3000))

            // 全程用同一个 id：解析、下载、入库都更新同一行，不再出现悬空的"解析中"
            val taskId = "dy-$idx"
            update(taskId, url, "解析中", 0, "")
            val (vid, mediaUrl, title) = try {
                DouyinApi.parseSingle(url)
            } catch (e: Exception) {
                coolUntil.set(max(coolUntil.get(), System.currentTimeMillis() + 25_000))
                update(taskId, url, "失败", 0, e.message ?: "解析失败")
                continue
            }
            if (Downloader.alreadyDone("dy:" + vid, vid, existing)) {
                update(taskId, title, "跳过", 100, "已存在，跳过")
                continue
            }

            update(taskId, title, "下载中", 0, "")
            val cache = File(ctx.cacheDir, "audio").apply { mkdirs() }
            val raw = File(cache, "dy_$vid.mp4")
            // 提速：16 连接 Range 分片并行下载。downloadParallel 会先探测 Range，
            // 抖音 CDN 若不支持或分片不完整，内部自动退回单连接 downloadStream，
            // 因此这里不会比原来更脆弱。
            val (okDl, why) = Downloader.downloadParallel(
                mediaUrl, raw, 16,
                DouyinApi.DY_UA, "https://www.douyin.com/", Prefs.dyCookie, cancelled,
                onProgress = { got, total, spd ->
                    val pct = if (total > 0) (got * 100.0 / total).toInt() else 0
                    update(taskId, title, "下载中", pct, "${Downloader.fmt(got.toDouble())}/${Downloader.fmt(total.toDouble())} ${Downloader.fmt(spd)}/s")
                },
                onMerge = { mp -> update(taskId, title, "合并中", 100, "合并分片 ${mp}%") }
            )
            if (!okDl) {
                update(taskId, title, why, 0, why)
                if (why == "已中断") return ok
                continue
            }
            update(taskId, title, "封装中", 100, "无损抽取音频（不转码）")
            val target = File(cache, "dy_$vid.m4a")
            if (!Downloader.mux(raw, target)) {
                raw.delete()
                update(taskId, title, "失败", 0, "封装失败（无法直接拷贝音轨）")
                continue
            }
            raw.delete()
            update(taskId, title, "入库", 100, "写入下载目录")
            val saved = Downloader.saveToLibrary(ctx, target, "$title.m4a", "audio/mp4", relDir)
            if (saved != null) Prefs.markDone("dy:" + vid)
            if (saved != null) {
                val cover = DouyinApi.takeCover(vid)
                if (cover != null && cover.first.isNotBlank())
                    CoverStore.save(ctx, CoverStore.keyFor(AudioLibrary.DOUYIN, title),
                        cover.first, cover.second)
            }
            target.delete()
            if (saved == null) {
                update(taskId, title, "失败", 0, "写入下载目录失败")
                continue
            }
            update(taskId, title, "完成", 100, "已保存到 $relDir/$saved")
            ok++
        }
        return ok
    }
}
