package com.audiofang.app

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

sealed class JobSpec {
    data class Bili(val title: String, val bvid: String, val pages: List<BiliApi.Page>, val chosen: List<Int>,
                  // 封面地址，仅用于播放页/通知栏大图标，不参与选轨与入库命名
                  val pic: String = "") : JobSpec()
    data class Douyin(val items: List<String>, val folder: String?) : JobSpec()
    data class Youtube(val items: List<String>, val folder: String?) : JobSpec()
    data class Extract(val uris: List<android.net.Uri>) : JobSpec()
}

/**
 * 任务队列。
 *
 * v1.6.8 起**按平台分队列**：同一个平台严格串行，不同平台互不等待。
 * 这样"粘贴油管链接后立刻粘贴抖音链接"两边能同时解析下载，而抖音合集
 * 内部仍保持逐条节流（风控冷却依赖串行节奏，不能打散）。
 */
object Engine {
    private val queues = ConcurrentHashMap<String, ConcurrentLinkedQueue<JobSpec>>()
    val cancelled = AtomicBoolean(false)

    fun platformOf(j: JobSpec): String = when (j) {
        is JobSpec.Bili -> "bili"
        is JobSpec.Douyin -> "douyin"
        is JobSpec.Youtube -> "youtube"
        is JobSpec.Extract -> "extract"
    }

    fun enqueue(j: JobSpec) {
        cancelled.set(false)
        queues.getOrPut(platformOf(j)) { ConcurrentLinkedQueue() }.add(j)
    }

    /** 只取指定平台的队首；该平台为空返回 null，不影响其它平台 */
    fun poll(platform: String): JobSpec? = queues[platform]?.poll()

    fun hasPending(platform: String): Boolean = queues[platform]?.isNotEmpty() == true

    /** 当前仍有待办的平台集合 */
    fun pendingPlatforms(): Set<String> {
        val out = LinkedHashSet<String>()
        for ((k, q) in queues) if (q.isNotEmpty()) out += k
        return out
    }

    fun isEmpty(): Boolean {
        for (q in queues.values) if (q.isNotEmpty()) return false
        return true
    }

    fun cancel() {
        cancelled.set(true)
        for (q in queues.values) q.clear()
    }

    fun reset() { cancelled.set(false) }
}
