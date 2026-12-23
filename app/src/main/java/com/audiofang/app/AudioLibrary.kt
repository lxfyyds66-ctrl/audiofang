package com.audiofang.app

import android.content.Context
import android.net.Uri
import android.provider.MediaStore

/**
 * 播放页的数据来源：把已经转换入库的音频从 MediaStore 里捞出来。
 *
 * 一个容易踩错的事实：本应用是用 [MediaStore.Downloads] 入库的（见 Downloader.saveToLibrary），
 * 不是 MediaStore.Audio。所以列表必须查 Downloads 集合，否则一条都查不到；
 * 而 Downloads 没有 DURATION 列（时长只在 Audio/Video 表里），于是时长走一次
 * best-effort 的 Audio 查询按 _ID 补齐——两个集合都是 files 表的视图，_ID 一致。
 * 补不到就显示 0，列表照常工作，不为此扫全库元数据。
 *
 * 不需要任何存储权限：只列本应用自己写入的文件，作用域存储本来就允许。
 */
object AudioLibrary {

    /** 音频坊所有产出都在这个前缀下（B站/抖音/YouTube/提取 各自一个子目录，批量还会再套一层标题目录）。 */
    private const val ROOT = "Download/音频坊/"

    data class AudioItem(
        val id: Long,
        val title: String,
        val uri: Uri,
        val mimeType: String,
        val size: Long,
        val dateAddedSec: Long,
        val relativePath: String,
        val durationMs: Long,
        val platform: String
    )

    /** 平台标识，和任务列表用的 kind 保持同一套字面量。 */
    const val ALL = "all"
    const val BILI = "bili"
    const val DOUYIN = "douyin"
    const val YOUTUBE = "youtube"
    const val EXTRACT = "extract"
    const val FAV = "fav"

    private val PROJECTION = arrayOf(
        MediaStore.MediaColumns._ID,
        MediaStore.MediaColumns.DISPLAY_NAME,
        MediaStore.MediaColumns.MIME_TYPE,
        MediaStore.MediaColumns.SIZE,
        MediaStore.MediaColumns.DATE_ADDED,
        MediaStore.MediaColumns.RELATIVE_PATH
    )

    /**
     * 从新到旧排列（按入库时间 DATE_ADDED 倒序，同一秒内再按 _ID 倒序兜底）。
     * 必须在 IO 线程调用。
     */
    fun list(ctx: Context, platform: String = ALL): List<AudioItem> {
        val rows = mutableListOf<AudioItem>()
        val sel = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
        val args = arrayOf("$ROOT%")
        val sort = "${MediaStore.MediaColumns.DATE_ADDED} DESC, ${MediaStore.MediaColumns._ID} DESC"
        runCatching {
            ctx.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, PROJECTION, sel, args, sort
            )?.use { c ->
                val iId = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val iName = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val iMime = c.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                val iSize = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val iDate = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
                val iPath = c.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
                while (c.moveToNext()) {
                    val id = c.getLong(iId)
                    val path = c.getString(iPath) ?: ""
                    val mime = c.getString(iMime) ?: ""
                    // 只收音频：Downloads 里万一混进别的类型，播放会直接失败
                    if (!mime.startsWith("audio/")) continue
                    rows += AudioItem(
                        id = id,
                        title = stripExt(c.getString(iName) ?: ""),
                        uri = android.content.ContentUris.withAppendedId(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI, id
                        ),
                        mimeType = mime,
                        size = c.getLong(iSize),
                        dateAddedSec = c.getLong(iDate),
                        relativePath = path,
                        durationMs = 0L,
                        platform = platformOf(path)
                    )
                }
            }
        }
        val dur = durations(ctx)
        val merged = rows.map { it.copy(durationMs = dur[it.id] ?: 0L) }
        return if (platform == ALL) merged else merged.filter { it.platform == platform }
    }

    /** 时长补齐：查不到（设备没把这些文件归进 Audio 表）就返回空表，不影响列表。 */
    private fun durations(ctx: Context): Map<Long, Long> {
        val map = HashMap<Long, Long>()
        runCatching {
            val proj = arrayOf(MediaStore.MediaColumns._ID, MediaStore.Audio.Media.DURATION)
            ctx.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, proj,
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?", arrayOf("$ROOT%"), null
            )?.use { c ->
                val iId = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val iDur = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                while (c.moveToNext()) {
                    val d = c.getLong(iDur)
                    if (d > 0) map[c.getLong(iId)] = d
                }
            }
        }
        return map
    }

    private fun platformOf(path: String): String = when {
        path.contains("/B站") -> BILI
        path.contains("/抖音") -> DOUYIN
        path.contains("/YouTube") -> YOUTUBE
        path.contains("/提取") -> EXTRACT
        else -> ALL
    }

    fun platformLabel(kind: String): String = when (kind) {
        BILI -> "B站"
        DOUYIN -> "抖音"
        YOUTUBE -> "油管"
        EXTRACT -> "本地提取"
        FAV -> "收藏"
        else -> "音频坊"
    }

    /**
     * 删除一个音频文件。只删本应用自己入库的文件（作用域存储下 contentResolver.delete 对我们
     * 拥有的行有效），删除失败返回 false 交给上层提示，不静默吞掉。
     */
    fun delete(ctx: Context, item: AudioItem): Boolean = runCatching {
        ctx.contentResolver.delete(item.uri, null, null) > 0
    }.getOrDefault(false)

    fun sizeText(bytes: Long): String = when {
        bytes <= 0 -> "未知大小"
        bytes >= 1024L * 1024 * 1024 -> String.format("%.2f GB", bytes / 1024.0 / 1024 / 1024)
        bytes >= 1024L * 1024 -> String.format("%.1f MB", bytes / 1024.0 / 1024)
        else -> String.format("%.0f KB", bytes / 1024.0)
    }

    fun durationText(ms: Long): String {
        if (ms <= 0) return "时长未知"
        val s = ms / 1000
        return if (s >= 3600) String.format("%d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
        else String.format("%d:%02d", s / 60, s % 60)
    }

    fun clockText(ms: Long): String {
        if (ms <= 0) return "0:00"
        val s = ms / 1000
        return if (s >= 3600) String.format("%d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
        else String.format("%d:%02d", s / 60, s % 60)
    }

    private fun stripExt(name: String): String {
        val i = name.lastIndexOf('.')
        return if (i > 0) name.substring(0, i) else name
    }
}
