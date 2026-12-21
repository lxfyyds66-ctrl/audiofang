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
import java.util.concurrent.atomic.AtomicBoolean

class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = AtomicBoolean(false)
    private lateinit var builder: NotificationCompat.Builder

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "下载任务", NotificationManager.IMPORTANCE_LOW)
        )
        val cancelPi = PendingIntent.getService(
            this, 0,
            Intent(this, DownloadService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE
        )
        builder = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("音频坊")
            .setContentText("准备中")
            .setOngoing(true)
            .addAction(0, "停止", cancelPi)
        ServiceCompat.startForeground(
            this, NOTIF_ID, builder.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            Engine.cancel()
            return START_NOT_STICKY
        }
        Engine.reset()
        scope.launch {
            if (running.compareAndSet(false, true)) {
                try { runQueue() } finally { running.set(false) }
            }
        }
        return START_NOT_STICKY
    }

    private fun notify(label: String, detail: String, progress: Int) {
        try {
            builder.setContentTitle(label).setContentText(detail).setProgress(100, progress, false)
            NotificationManagerCompat.from(this).notify(NOTIF_ID, builder.build())
        } catch (_: SecurityException) {
        }
    }

    private suspend fun runQueue() {
        while (!Engine.cancelled.get()) {
            val job = Engine.poll() ?: break
            val outcome = runCatching {
                when (job) {
                    is JobSpec.Bili -> Downloader.runBiliJob(this@DownloadService, job, { Engine.cancelled.get() }) { taskId, label, status, progress, detail ->
                        TaskStore.upsert(Task(taskId, "bili", label, status, progress, detail))
                        notify(label, "$status  $detail", progress)
                    }
                    is JobSpec.Douyin -> DouyinDownloader.runDouyinJob(this@DownloadService, job, { Engine.cancelled.get() }) { taskId, label, status, progress, detail ->
                        TaskStore.upsert(Task(taskId, "douyin", label, status, progress, detail))
                        notify(label, "$status  $detail", progress)
                    }
                    is JobSpec.Youtube -> YoutubeClient.runYoutubeJob(this@DownloadService, job, { Engine.cancelled.get() }) { taskId, label, status, progress, detail ->
                        TaskStore.upsert(Task(taskId, "youtube", label, status, progress, detail))
                        notify(label, "$status  $detail", progress)
                    }
                    is JobSpec.Extract -> ExtractEngine.runExtract(this@DownloadService, job.uris, { Engine.cancelled.get() }) { taskId, label, status, progress, detail ->
                        TaskStore.upsert(Task(taskId, "extract", label, status, progress, detail))
                        notify(label, "$status  $detail", progress)
                    }
                }
            }
            outcome.onFailure { e ->
                TaskStore.upsert(
                    Task("err-" + System.currentTimeMillis(), "bili", "任务异常中断", "失败", 0,
                        "内部错误：" + (e.message ?: e.javaClass.simpleName) + "（已阻止闪退，请截图发我）")
                )
            }
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }


    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    companion object {
        const val CHANNEL = "download"
        const val NOTIF_ID = 1
        const val ACTION_CANCEL = "com.audiofang.app.CANCEL"
    }
}
