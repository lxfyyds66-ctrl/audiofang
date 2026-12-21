package com.audiofang.app

import java.util.concurrent.CopyOnWriteArrayList

data class Task(
    val id: String,
    val kind: String,        // bili / douyin / youtube / extract
    val label: String,       // 显示名
    val status: String,      // 等待 / 取音轨 / 下载中 / 封装中 / 入库 / 完成 / 失败 / 跳过 / 已中断
    val progress: Int = 0,
    val detail: String = ""
)

object TaskStore {
    val tasks = CopyOnWriteArrayList<Task>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun onUpdate(l: () -> Unit) { listeners += l }
    fun removeUpdate(l: () -> Unit) { listeners -= l }

    fun changed() { listeners.forEach { try { it() } catch (_: Exception) {} } }

    fun upsert(t: Task) {
        val i = tasks.indexOfFirst { it.id == t.id }
        if (i >= 0) tasks[i] = t else tasks += t
        changed()
    }

    fun clearDone() {
        tasks.removeAll { it.status in setOf("完成", "失败", "跳过", "已中断") }
        changed()
    }
}
