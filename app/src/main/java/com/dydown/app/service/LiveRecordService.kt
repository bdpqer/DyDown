package com.dydown.app.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.dydown.app.DyDownApp
import com.dydown.app.data.HStatus
import com.dydown.app.data.HistoryRepo
import com.dydown.app.data.TStatus
import com.dydown.app.data.TaskRepo
import com.dydown.app.download.Ffmpeg
import com.dydown.app.download.HevcFlv
import com.dydown.app.download.LiveRecorder
import com.dydown.app.download.MediaStoreWriter
import com.dydown.app.download.Notifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * 直播录制服务：前台服务，录制到停止为止（没有时长上限）。
 * H.264 的 FLV 直接原样保存；HEVC 的 FLV 很多播放器放不了，
 * 录完转成 H.264 MP4 后只保留 MP4（转换失败则退回原始 FLV）。
 */
class LiveRecordService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Notifier.createChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                job?.cancel()
                return START_NOT_STICKY
            }
            else -> {
                val taskId = intent?.getLongExtra(EXTRA_TASK_ID, -1L) ?: -1L
                val url = intent?.getStringExtra(EXTRA_URL)
                val title = intent?.getStringExtra(EXTRA_TITLE) ?: "直播录制"
                if (taskId > 0 && !url.isNullOrEmpty()) {
                    startRecord(taskId, url, title)
                } else {
                    stopSelf()
                }
            }
        }
        return START_STICKY
    }

    private fun startRecord(taskId: Long, url: String, title: String) {
        ServiceCompat.startForeground(
            this,
            NOTI_ID,
            notification(title, 0, "录制中…"),
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )

        job = scope.launch {
            val hls = url.contains(".m3u8", ignoreCase = true)
            // HLS 只能交给 ffmpeg 拉流，先落 TS（没有 moov 尾部，中途停止也不会整段作废）；
            // FLV 则直接按字节录，最省 CPU。
            val tmp = File(cacheDir, "live_$taskId.${if (hls) "ts" else "flv"}")
            runCatching { tmp.delete() }
            android.util.Log.d(
                "DyDown",
                "live start task=$taskId hls=$hls host=${runCatching { java.net.URI(url).host }.getOrNull()}"
            )
            try {
                TaskRepo.setStatus(this@LiveRecordService, taskId, TStatus.RUNNING)
                if (hls) {
                    Ffmpeg.recordHls(this@LiveRecordService, url, tmp) { bytes ->
                        TaskRepo.setProgress(this@LiveRecordService, taskId, 0, bytes, -1)
                        updateNotification(title, bytes)
                    }
                } else {
                    LiveRecorder.record(url, tmp) { bytes ->
                        TaskRepo.setProgress(this@LiveRecordService, taskId, 0, bytes, -1)
                        updateNotification(title, bytes)
                    }
                }
                withContext(NonCancellable) { finalize(taskId, tmp, hls) }
            } catch (e: CancellationException) {
                // 用户主动停止 = 正常结束，已经录到的内容要保住
                withContext(NonCancellable) { finalize(taskId, tmp, hls) }
                throw e
            } catch (e: Exception) {
                withContext(NonCancellable) {
                    val msg = e.message ?: "录制失败"
                    // 流被掐断 / 读超时时通常已经录到了大段内容，
                    // 先按正常流程落盘保住，只有确实没内容才判失败并清理。
                    val saved = runCatching { finalize(taskId, tmp, hls) }.getOrDefault(false)
                    if (!saved) {
                        TaskRepo.setStatus(this@LiveRecordService, taskId, TStatus.FAILED, msg)
                        HistoryRepo.finishByTask(
                            this@LiveRecordService, taskId, HStatus.FAILED, error = msg
                        )
                        runCatching { tmp.delete() }
                    } else {
                        android.util.Log.d("DyDown", "live stream ended early but saved: $msg")
                    }
                }
            } finally {
                ServiceCompat.stopForeground(this@LiveRecordService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    /** @return 是否成功把成品写入相册（false 表示无有效内容或写入失败） */
    private suspend fun finalize(taskId: Long, tmp: File, hls: Boolean): Boolean {
        if (!tmp.exists() || tmp.length() < 1024) {
            TaskRepo.setStatus(this, taskId, TStatus.FAILED, "没有录到数据")
            HistoryRepo.finishByTask(this, taskId, HStatus.FAILED, error = "没有录到数据")
            return false
        }
        // H.264 的 FLV 直接保存原样（通用，手机播放器都能放）；
        // HEVC 的 FLV 很多播放器放不了，转成 H.264 MP4 后只保留 MP4。
        val hevc = !hls && HevcFlv.isHevc(tmp)
        val mp4 = File(cacheDir, "live_$taskId.mp4")
        val converted = if (hevc) Ffmpeg.hevcFlvToH264Mp4(this, tmp, mp4) else false
        val src: File
        val ext: String
        val mime: String
        when {
            converted -> {
                src = mp4
                ext = "mp4"
                mime = "video/mp4"
            }
            hls -> {
                src = tmp
                ext = "ts"
                mime = "video/mp2t"
            }
            else -> {
                src = tmp
                ext = "flv"
                mime = "video/x-flv"
            }
        }
        android.util.Log.d(
            "DyDown",
            "live finalize task=$taskId hls=$hls hevc=$hevc converted=$converted " +
                "ext=$ext ${src.length()}B"
        )

        val task = TaskRepo.byId(this, taskId)
        val base = (task?.title?.ifBlank { "live" } ?: "live")
            .replace(Regex("""[\\/:*?"<>|\r\n\t]"""), "_")
            .take(50)
        val name = "${base}_$taskId.$ext"

        // 直播成品跟随设置页的视频目录（此前硬编码 Movies/DyDown，设置项对直播无效）
        val dir = (application as DyDownApp).prefs.saveDir.trim().trimEnd('/')
            .ifBlank { "Movies/DyDown" } + "/live"
        val bytes = src.length()
        val saved = runCatching {
            MediaStoreWriter(this).saveVideo(src, name, dir, mime)
        }.onSuccess { uri ->
            TaskRepo.setStatus(this, taskId, TStatus.DONE)
            HistoryRepo.finishByTask(this, taskId, HStatus.OK, uri.toString(), dir, bytes)
        }.onFailure {
            val msg = "写入相册失败：${it.message}"
            TaskRepo.setStatus(this, taskId, TStatus.FAILED, msg)
            HistoryRepo.finishByTask(this, taskId, HStatus.FAILED, savedDir = dir, error = msg)
        }.isSuccess

        // 转成功就只留 MP4，原始 HEVC FLV 删掉；失败则保留原始 FLV
        runCatching {
            if (converted) tmp.delete() else if (hevc) runCatching { mp4.delete() }
        }
        return saved
    }

    private fun notification(title: String, bytes: Long, text: String) =
        Notifier.build(
            this,
            Notifier.CH_LIVE,
            title,
            "$text ${size(bytes)}",
            -1,
            true,
            listOf(
                NotificationCompat.Action.Builder(
                    0, "停止录制", Notifier.stopAction(this, ACTION_STOP)
                ).build()
            )
        )

    private fun updateNotification(title: String, bytes: Long) {
        val nm = getSystemService(android.app.NotificationManager::class.java) ?: return
        nm.notify(NOTI_ID, notification(title, bytes, "已录制"))
    }

    private fun size(bytes: Long): String =
        if (bytes < 1024 * 1024) String.format(Locale.US, "%.0f KB", bytes / 1024f)
        else String.format(Locale.US, "%.1f MB", bytes / 1024f / 1024f)

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val NOTI_ID = 2001
        const val EXTRA_TASK_ID = "task_id"
        const val EXTRA_URL = "url"
        const val EXTRA_TITLE = "title"
        const val ACTION_STOP = "com.dydown.action.STOP_RECORD"

        fun start(context: Context, taskId: Long, url: String, title: String) {
            val i = Intent(context, LiveRecordService::class.java).apply {
                putExtra(EXTRA_TASK_ID, taskId)
                putExtra(EXTRA_URL, url)
                putExtra(EXTRA_TITLE, title)
            }
            context.startForegroundService(i)
        }

        fun stop(context: Context) {
            val i = Intent(context, LiveRecordService::class.java).setAction(ACTION_STOP)
            context.startService(i)
        }
    }
}
