package com.audiofang.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * 下载前台服务。
 *
 * v1.6.8 两处变化：
 * 1) 卡片首行小图标改用应用图标（按密度提供的 ic_stat_audio.png），不再用系统下载箭头；
 * 2) 调度从"全局单队列串行"改为**每个平台一条 worker**：B站、抖音、油管可同时解析下载，
 *    同一平台内部仍然排队串行 —— 抖音的随机间隔与 25s 冷却依赖这个节奏，
 *    并行会把它打散、提高风控概率，所以刻意不并行。
 */
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 正在跑 worker 的平台，putIfAbsent 保证一个平台同时只有一条 */
    private val busy = ConcurrentHashMap<String, Boolean>()
    /** 各平台最近一次状态，用于汇总通知 */
    private val latest = ConcurrentHashMap<String, String>()
    private val done = ConcurrentHashMap<String, Int>()

    private lateinit var summary: NotificationCompat.Builder

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "下载任务", NotificationManager.IMPORTANCE_LOW)
        )
        summary = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_audio)
            .setContentTitle("音频坊")
            .setContentText("准备中")
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setGroup(GROUP)
            .addAction(0, "停止", cancelIntent())
        ServiceCompat.startForeground(
            this, NOTIF_ID, AppIcon.withHeadIcon(summary.build(), this),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
    }

    private fun cancelIntent(): PendingIntent = PendingIntent.getService(
        this, 0,
        Intent(this, DownloadService::class.java).setAction(ACTION_CANCEL),
        PendingIntent.FLAG_IMMUTABLE
    )

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            Engine.cancel()
            latest.clear()
            notifySummary("已停止")
            return START_NOT_STICKY
        }
        Engine.reset()
        spawn()
        return START_NOT_STICKY
    }

    /** 为每个有待办的平台各起一条 worker；已在跑的平台跳过，靠它自己的循环继续消费 */
    private fun spawn() {
        for (p in Engine.pendingPlatforms()) {
            if (busy.putIfAbsent(p, true) != null) continue
            scope.launch {
                try {
                    drain(p)
                } finally {
                    busy.remove(p)
                }
                // 本条 worker 退出时该平台又排入了新任务，就再拉起一条；全空才收尾
                if (Engine.hasPending(p) && !Engine.cancelled.get()) spawn() else finishIfIdle()
            }
        }
    }

    private suspend fun drain(platform: String) {
        while (!Engine.cancelled.get()) {
            val job = Engine.poll(platform) ?: break
            val outcome = runCatching { runJob(job) }
            outcome.onFailure { e ->
                TaskStore.upsert(
                    Task("err-" + System.currentTimeMillis(), platform, "任务异常中断", "失败", 0,
                        "内部错误：" + (e.message ?: e.javaClass.simpleName) + "（已阻止闪退，请截图发我）")
                )
            }
        }
    }

    private suspend fun runJob(job: JobSpec) {
        when (job) {
            is JobSpec.Bili -> Downloader.runBiliJob(this, job, { Engine.cancelled.get() }) {
                    taskId, label, status, progress, detail ->
                    report("bili", taskId, label, status, progress, detail)
                }
            is JobSpec.Douyin -> DouyinDownloader.runDouyinJob(this, job, { Engine.cancelled.get() }) {
                    taskId, label, status, progress, detail ->
                    report("douyin", taskId, label, status, progress, detail)
                }
            is JobSpec.Youtube -> YoutubeClient.runYoutubeJob(this, job, { Engine.cancelled.get() }) {
                    taskId, label, status, progress, detail ->
                    report("youtube", taskId, label, status, progress, detail)
                }
            is JobSpec.Extract -> ExtractEngine.runExtract(this, job.uris, { Engine.cancelled.get() }) {
                    taskId, label, status, progress, detail ->
                    report("extract", taskId, label, status, progress, detail)
                }
        }
    }

    /** 一个平台一条通知：并行时各自进度互不覆盖，汇总通知只报平台数与总进度 */
    private fun report(platform: String, taskId: String, label: String, status: String,
                       progress: Int, detail: String) {
        TaskStore.upsert(Task(taskId, platform, label, status, progress, detail))
        latest[platform] = label
        done[platform] = progress
        val nm = NotificationManagerCompat.from(this)
        runCatching {
            val b = NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_audio)
                .setContentTitle(platformName(platform))
                .setContentText("$label  $status  $detail")
                .setProgress(100, progress, false)
                .setOngoing(status !in DONE_WORDS)
                .setSilent(true)
                .setOnlyAlertOnce(true)
                .setGroup(GROUP)
            if (openAppIntent() != null) b.setContentIntent(openAppIntent())
            nm.notify(NOTIF_ID_PLATFORM + idOf(platform), AppIcon.withHeadIcon(b.build(), this))
        }
        notifySummary(null)
    }

    private fun notifySummary(state: String?) {
        val n = if (latest.isEmpty()) {
            summary.setContentTitle("音频坊").setContentText(state ?: "准备中").setProgress(0, 0, false)
        } else {
            val active = latest.size
            val avg = (done.values.sum() / done.size).coerceIn(0, 100)
            summary
                .setContentTitle(if (active > 1) "音频坊 · $active 个平台同时下载" else "音频坊")
                .setContentText(state ?: latest.keys.joinToString("、") { platformName(it) } + "  $avg%")
                .setProgress(100, avg, false)
        }
        runCatching {
            NotificationManagerCompat.from(this)
                .notify(NOTIF_ID, AppIcon.withHeadIcon(n.build(), this))
        }
    }

    private fun openAppIntent(): PendingIntent? = runCatching {
        PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }.getOrNull()

    private fun idOf(platform: String): Int = when (platform) {
        "bili" -> 1; "douyin" -> 2; "youtube" -> 3; else -> 4
    }

    private fun platformName(p: String) = when (p) {
        "bili" -> "B站"; "douyin" -> "抖音"; "youtube" -> "油管"; else -> "本地提取"
    }

    private fun finishIfIdle() {
        if (busy.isNotEmpty()) return
        if (!Engine.isEmpty()) { spawn(); return }
        val nm = NotificationManagerCompat.from(this)
        for (i in 1..4) nm.cancel(NOTIF_ID_PLATFORM + i)
        latest.clear()
        done.clear()
        notifySummary("全部完成")
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    companion object {
        const val CHANNEL = "download"
        const val GROUP = "com.audiofang.app.download"
        const val NOTIF_ID = 1
        const val NOTIF_ID_PLATFORM = 10
        const val ACTION_CANCEL = "com.audiofang.app.CANCEL"
        val DONE_WORDS = setOf("完成", "失败", "跳过", "已中断")
    }
}
