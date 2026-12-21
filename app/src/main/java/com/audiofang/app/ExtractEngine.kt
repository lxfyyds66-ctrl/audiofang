package com.audiofang.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import kotlin.math.roundToInt

object ExtractEngine {
    const val REL_ROOT = "Download/音频坊/提取"

    private fun getExt(codec: String): String = when (codec.lowercase()) {
        "aac", "alac" -> "m4a"
        "mp3" -> "mp3"
        "flac" -> "flac"
        "opus" -> "opus"
        "vorbis" -> "ogg"
        "ac3" -> "ac3"
        "eac3" -> "eac3"
        else -> "mka"
    }

    private fun mimeOf(ext: String) = when (ext) {
        "mp3" -> "audio/mpeg"
        "flac" -> "audio/flac"
        "opus" -> "audio/ogg"
        "ogg" -> "audio/ogg"
        "ac3", "eac3" -> "audio/ac3"
        "mka" -> "audio/x-matroska"
        else -> "audio/mp4"
    }

    private fun queryDisplayName(ctx: Context, uri: Uri): String? {
        if (uri.scheme == "content") {
            ctx.contentResolver.query(
                uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null
            )?.use { c -> if (c.moveToFirst()) return c.getString(0) }
            return uri.lastPathSegment
        }
        return uri.lastPathSegment
    }

    private fun hasExtracted(ctx: Context, relDir: String): Boolean {
        val c = ctx.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.MediaColumns._ID),
            MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?", arrayOf("$relDir%"), null
        )
        c?.use { return it.count > 0 }
        return false
    }

    private class ProbeResult(val mediaInformation: com.arthenica.ffmpegkit.MediaInformation?, val errorText: String?)

    private fun probeFile(path: String): ProbeResult {
        val session = FFprobeKit.getMediaInformation(path)
        val mi = session.mediaInformation
        return if (mi != null) ProbeResult(mi, null) else {
            val logs = try { session.allLogsAsString ?: "" } catch (_: Exception) { "" }
            ProbeResult(null, logs.takeLast(300).ifBlank { "ffprobe 无输出" })
        }
    }

    private fun copyUriToCache(
        ctx: Context,
        uri: Uri,
        target: File,
        totalHint: Long,
        cancelled: () -> Boolean,
        onProgress: (Long, Long) -> Unit
    ): Boolean {
        try {
            val ins = ctx.contentResolver.openInputStream(uri) ?: return false
            try {
                val fos = java.io.FileOutputStream(target)
                try {
                    val buf = ByteArray(512 * 1024)
                    var got = 0L
                    val total = if (totalHint > 0) totalHint else 0L
                    var tMark = System.currentTimeMillis()
                    while (true) {
                        if (cancelled()) return false
                        val n = ins.read(buf)
                        if (n < 0) break
                        fos.write(buf, 0, n)
                        got += n
                        val now = System.currentTimeMillis()
                        if (now - tMark >= 1000) {
                            onProgress(got, total)
                            tMark = now
                        }
                    }
                    return true
                } finally {
                    try { fos.close() } catch (_: Exception) {}
                }
            } finally {
                try { ins.close() } catch (_: Exception) {}
            }
        } catch (_: Exception) {
            return false
        }
    }

    /** 本地视频 → 无损抽取全部音轨（原样拷贝 + 编码一致性校验 + 完整解码校验）。
     *  已提取过的自动跳过；fd 直读失败自动回退缓存中转。必须在 IO 线程调用。 */
    fun runExtract(
        ctx: Context,
        uris: List<Uri>,
        cancelled: () -> Boolean,
        update: (String, String, String, Int, String) -> Unit
    ): Int {
        var ok = 0
        for ((idx, uri) in uris.withIndex()) {
            if (cancelled()) return ok
            val displayName = queryDisplayName(ctx, uri) ?: "视频$idx"
            val taskId = "ex-$idx-" + displayName.hashCode()
            val base = Downloader.safeName(displayName.substringBeforeLast('.'))
            val srcExt = displayName.substringAfterLast('.', "video").lowercase()
            val outRel = "$REL_ROOT/$base"

            update(taskId, displayName, "探测音轨", 0, "")
            val pfd = try {
                ctx.contentResolver.openFileDescriptor(uri, "r")
            } catch (_: Exception) { null }
            if (pfd == null) {
                update(taskId, displayName, "失败", 0, "打不开这个文件")
                continue
            }
            val fdPath = "/proc/self/fd/" + pfd.fd

            var localCopy: File? = null
            fun ensureLocalCopy(): File? {
                if (localCopy != null) return localCopy
                val dir = ctx.externalCacheDir ?: ctx.cacheDir
                val f = File(dir, "ext_" + System.currentTimeMillis() + ".mp4")
                update(taskId, displayName, "读取文件", 0, "拷贝到缓存中转……")
                val okCopy = copyUriToCache(ctx, uri, f, pfd.statSize, cancelled) { got, total ->
                    val pct = if (total > 0) (got * 100.0 / total).roundToInt() else 0
                    update(taskId, displayName, "读取文件", pct, Downloader.fmt(got.toDouble()) + "/" + Downloader.fmt(total.toDouble()))
                }
                return if (okCopy) { localCopy = f; f } else { f.delete(); null }
            }

            try {
                var probeRes = probeFile(fdPath)
                var sourcePath = fdPath
                if (probeRes.mediaInformation == null) {
                    update(taskId, displayName, "探测音轨", 0, "直读失败，改为缓存中转")
                    val f = ensureLocalCopy() ?: run {
                        update(taskId, displayName, "失败", 0, "拷贝到缓存失败：" + (probeRes.errorText?.takeLast(160) ?: ""))
                        return ok
                    }
                    sourcePath = f.absolutePath
                    probeRes = probeFile(sourcePath)
                    if (probeRes.mediaInformation == null) {
                        f.delete()
                        update(taskId, displayName, "失败", 0, "ffprobe 无法读取：" + (probeRes.errorText?.takeLast(200) ?: ""))
                        continue
                    }
                }

                val streams = probeRes.mediaInformation!!.streams ?: emptyList()
                val audioStreams = streams.filter { it.type == "audio" }
                if (audioStreams.isEmpty()) {
                    update(taskId, displayName, "跳过", 0, "未发现音轨（探测成功，确实没有音频流）")
                    continue
                }
                if (hasExtracted(ctx, outRel)) {
                    update(taskId, displayName, "跳过", 100, "已提取过（跳过整批）")
                    continue
                }

                val cache = File(ctx.cacheDir, "audio").apply { mkdirs() }
                var fileOk = 0
                for ((ordinal, st) in audioStreams.withIndex()) {
                    if (cancelled()) { update(taskId, displayName, "已中断", 0, "已中断"); return ok }
                    val codec = (st.codec ?: "unknown").lowercase()
                    val ext = getExt(codec)
                    // 保留原文件名；多音轨时才加最小限度的区分后缀
                    val trackName = if (audioStreams.size == 1) {
                        "$base.$ext"
                    } else {
                        "$base 音轨${ordinal + 1}-$codec.$ext"
                    }
                    update(taskId, displayName, "提取中", (ordinal * 100 / audioStreams.size), "音轨" + (ordinal + 1) + "：" + codec + " → " + trackName)
                    val temp = File(cache, ".ext-" + System.currentTimeMillis() + "-" + ordinal + "." + ext)
                    var r1 = FFmpegKit.execute(
                        "-y -i $sourcePath -map 0:${st.index} -map_metadata 0 -c:a copy -vn -sn -dn ${temp.absolutePath}"
                    )
                    if (!ReturnCode.isSuccess(r1.returnCode) && sourcePath == fdPath) {
                        val f = ensureLocalCopy()
                        if (f != null) {
                            sourcePath = f.absolutePath
                            r1 = FFmpegKit.execute(
                                "-y -i $sourcePath -map 0:${st.index} -map_metadata 0 -c:a copy -vn -sn -dn ${temp.absolutePath}"
                            )
                        }
                    }
                    if (!ReturnCode.isSuccess(r1.returnCode)) {
                        temp.delete()
                        update(taskId, displayName, "失败", 0, "音轨${ordinal + 1}（$codec）无法直接封装，未转码")
                        continue
                    }
                    val outCodec = FFprobeKit.getMediaInformation(temp.absolutePath)
                        .mediaInformation?.streams?.firstOrNull()?.codec ?: ""
                    val decode = FFmpegKit.execute("-v error -xerror -i ${temp.absolutePath} -map 0:a:0 -f null -")
                    if (outCodec != codec || !ReturnCode.isSuccess(decode.returnCode)) {
                        temp.delete()
                        update(taskId, displayName, "失败", 0, "音轨${ordinal + 1}（$codec）校验未通过")
                        continue
                    }
                    val saved = Downloader.saveToLibrary(ctx, temp, trackName, mimeOf(ext), outRel)
                    temp.delete()
                    if (saved == null) {
                        update(taskId, displayName, "失败", 0, "音轨${ordinal + 1} 写入下载目录失败")
                        continue
                    }
                    fileOk++
                }
                if (fileOk > 0) {
                    ok++
                    update(taskId, displayName, "完成", 100, "提取 $fileOk/${audioStreams.size} 条音轨 → $outRel")
                } else if (!cancelled()) {
                    update(taskId, displayName, "失败", 0, "没有成功提取的音轨")
                }
            } finally {
                localCopy?.delete()
                try { pfd.close() } catch (_: Exception) {}
            }
        }
        return ok
    }
}
