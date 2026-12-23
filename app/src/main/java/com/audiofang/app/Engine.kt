package com.audiofang.app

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

object Engine {
    private val queue = ConcurrentLinkedQueue<JobSpec>()
    val cancelled = AtomicBoolean(false)
    fun enqueue(j: JobSpec) { cancelled.set(false); queue.add(j) }
    fun poll(): JobSpec? = queue.poll()
    fun cancel() { cancelled.set(true); queue.clear() }
    fun reset() { cancelled.set(false) }
}
