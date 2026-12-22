package com.audiofang.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

class ExtractActivity : AppCompatActivity() {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var taskList: LinearLayout
    private val listener = { runOnUiThread { renderTasks() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        setContentView(R.layout.activity_extract)
        taskList = findViewById(R.id.taskList)
        findViewById<Button>(R.id.btnPick).setOnClickListener { pickVideos() }
        findViewById<Button>(R.id.btnBack).setOnClickListener { finish() }
        TaskStore.onUpdate(listener)
        renderTasks()
    }

    override fun onDestroy() {
        super.onDestroy()
        TaskStore.removeUpdate(listener)
        uiScope.cancel()
    }

    private fun pickVideos() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "video/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        startActivityForResult(Intent.createChooser(intent, "选择要提取音轨的视频"), 11)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 11 || resultCode != RESULT_OK || data == null) return
        val uris = mutableListOf<Uri>()
        data.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { uris += it }
        } ?: data.data?.let { uris += it }
        if (uris.isEmpty()) {
            Toast.makeText(this, "没有选中文件", Toast.LENGTH_SHORT).show()
            return
        }
        Engine.enqueue(JobSpec.Extract(uris))
        ContextCompat.startForegroundService(this, Intent(this, DownloadService::class.java))
        Toast.makeText(this, "已加入队列（${uris.size} 个文件）", Toast.LENGTH_SHORT).show()
        renderTasks()
    }

    private fun renderTasks() {
        taskList.removeAllViews()
        if (TaskStore.tasks.isEmpty()) {
            val empty = TextView(this).apply {
                text = "选择手机里的视频文件（支持多选），无损抽取全部音轨。\n输出到 下载/音频坊/提取/，已提取过的自动跳过。"
                textSize = 13f
                setPadding(0, 12, 0, 12)
                UiTheme.body(this)
            }
            taskList.addView(empty)
            return
        }
        val tagOf = mapOf("extract" to "提取", "bili" to "B站", "douyin" to "抖音", "youtube" to "YouTube")
        for (t in TaskStore.tasks) {
            val tag = tagOf[t.kind] ?: ""
            val row = TextView(this).apply {
                text = (if (tag.isNotBlank()) "[$tag] " else "") + t.label +
                        "\n${t.status}${if (t.progress in 1..99) " ${t.progress}%" else ""}" +
                        (if (t.detail.isNotBlank()) "\n${t.detail}" else "")
                textSize = 13f
                setPadding(0, 12, 0, 12)
                UiTheme.body(this)
            }
            taskList.addView(
                row,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
            taskList.addView(View(this).apply {
                setBackgroundColor(UiTheme.divider(context))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
            })
        }
    }
}
