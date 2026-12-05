package com.dydown.app.download

import android.content.Context
import android.util.Log
import android.webkit.CookieManager
import com.dydown.app.core.Http
import com.yausername.ffmpeg.FFmpeg
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * FFmpeg 封装：
 *  - FLV/TS → MP4 无损转封装（-c copy，不重新编码）；
 *  - HLS（m3u8）直播录制，先落 MPEG-TS，停止后再转 MP4。
 *
 * youtubedl-android 0.14.0 只暴露了 FFmpeg.init()，没有 execute()。
 * ffmpeg 可执行体是 lib/arm64-v8a/libffmpeg.so，但它依赖压缩包解出来的
 * libav*.so；启动前必须把 LD_LIBRARY_PATH 指到
 * `no_backup/youtubedl-android/packages/ffmpeg/usr/lib`，否则会报
 * "library libavdevice.so not found"。
 */
object Ffmpeg {

    @Volatile
    private var binary: File? = null

    @Volatile
    private var probed = false

    private fun locate(context: Context): File? {
        if (probed) return binary
        probed = true
        binary = runCatching {
            FFmpeg.getInstance().init(context.applicationContext)

            // 1) 优先用 nativeLibraryDir 里随 APK 打包的可执行体（有执行权限保证）
            val native = File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so")
            if (native.exists() && native.length() > 100_000) return@runCatching native

            // 2) 退一步：init() 解压出来的目录
            context.filesDir.walkTopDown()
                .maxDepth(4)
                .firstOrNull { it.isFile && it.name == "ffmpeg" && it.length() > 100_000 }
        }.getOrNull()
        return binary
    }

    /** ffmpeg 依赖的 libav*.so 所在目录（由 youtubedl-android 的 ffmpeg 包解压而来） */
    private fun libDir(context: Context): File? {
        val candidates = listOf(
            File(context.noBackupFilesDir, "youtubedl-android/packages/ffmpeg/usr/lib"),
            File(context.filesDir, "no_backup/youtubedl-android/packages/ffmpeg/usr/lib")
        )
        return candidates.firstOrNull { File(it, "libavcodec.so").isFile }
    }

    private fun processBuilder(context: Context, bin: File): ProcessBuilder? {
        val libs = libDir(context) ?: run {
            Log.w("DyDown", "ffmpeg libs not found, skip")
            return null
        }
        return ProcessBuilder(bin.absolutePath).apply {
            environment()["LD_LIBRARY_PATH"] = libs.absolutePath
            redirectErrorStream(true)
        }
    }

    suspend fun toMp4(context: Context, src: File, dest: File): Boolean = withContext(Dispatchers.IO) {
        if (!src.exists() || src.length() < 65_536) return@withContext false
        val bin = locate(context) ?: return@withContext false
        val pb = processBuilder(context, bin) ?: return@withContext false

        runCatching {
            runCatching { dest.delete() }
            pb.command(
                bin.absolutePath,
                "-y",
                "-hide_banner",
                "-loglevel", "error",
                "-i", src.absolutePath,
                "-c", "copy",
                "-movflags", "+faststart",
                dest.absolutePath
            )
            val log = File(context.cacheDir, "ffmpeg_convert.log")
            pb.redirectOutput(ProcessBuilder.Redirect.to(log))

            val process = pb.start()
            val finished = process.waitFor(180, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                process.waitFor(3, TimeUnit.SECONDS)
            }
            val ok = finished && process.exitValue() == 0 &&
                dest.exists() && dest.length() > 0
            if (!ok) {
                Log.w(
                    "DyDown",
                    "toMp4 failed exit=${if (finished) process.exitValue() else -1} " +
                        "src=${src.name} ${src.length()}B"
                )
            }
            ok
        }.getOrDefault(false)
    }

    /**
     * 把 HEVC FLV 转成通用的 H.264 MP4。
     * FFmpeg 5.1 不认识 FLV 里的 HEVC(codec id 12)，先由 HevcFlv 抽出 Annex-B
     * 裸流；音频仍直接从原 FLV 读（5.1 支持 AAC），最后编码成 H.264 + AAC。
     */
    suspend fun hevcFlvToH264Mp4(context: Context, src: File, dest: File): Boolean =
        withContext(Dispatchers.IO) {
            if (!src.exists() || src.length() < 65_536) return@withContext false
            val bin = locate(context) ?: return@withContext false
            val pb = processBuilder(context, bin) ?: return@withContext false

            val rawHevc = File(context.cacheDir, "hevc_${src.name}")
            runCatching { rawHevc.delete() }
            val info = HevcFlv.extract(src, rawHevc)
                ?: return@withContext false

            val result = try {
                runCatching {
                    runCatching { dest.delete() }
                    val cmd = mutableListOf(
                        bin.absolutePath,
                        "-y", "-hide_banner", "-loglevel", "error",
                        "-f", "hevc", "-r", info.fps.toString(), "-i", rawHevc.absolutePath
                    )
                    if (info.hasAudio) {
                        cmd.addAll(
                            listOf(
                                "-i", src.absolutePath,
                                "-filter_complex",
                                "[0:v]setpts=PTS-STARTPTS[v];[1:a]asetpts=PTS-STARTPTS[a]",
                                "-map", "[v]", "-map", "[a]",
                                "-c:v", "libx264", "-preset", "ultrafast",
                                "-crf", "26", "-pix_fmt", "yuv420p",
                                "-c:a", "aac", "-b:a", "128k"
                            )
                        )
                    } else {
                        cmd.addAll(
                            listOf(
                                "-vf", "setpts=PTS-STARTPTS", "-map", "0:v:0",
                                "-c:v", "libx264", "-preset", "ultrafast",
                                "-crf", "26", "-pix_fmt", "yuv420p"
                            )
                        )
                    }
                    cmd.addAll(listOf("-shortest", "-movflags", "+faststart", dest.absolutePath))
                    pb.command(cmd)
                    pb.redirectOutput(ProcessBuilder.Redirect.to(File(context.cacheDir, "ffmpeg_hevc.log")))

                    val process = pb.start()
                    val finished = process.waitFor(600, TimeUnit.SECONDS)
                    if (!finished) {
                        process.destroyForcibly()
                        process.waitFor(3, TimeUnit.SECONDS)
                    }
                    val ok = finished && process.exitValue() == 0 &&
                        dest.exists() && dest.length() > 0
                    if (!ok) {
                        Log.w(
                            "DyDown",
                            "hevc->h264 failed exit=${if (finished) process.exitValue() else -1} " +
                                "src=${src.name} ${src.length()}B"
                        )
                    }
                    ok
                }.getOrDefault(false)
            } finally {
                runCatching { rawHevc.delete() }
            }
            result
        }

    /** 直播 CDN 需要的请求头：ffmpeg 不会自动带 WebView 的 Cookie/Referer */
    private fun liveHeaders(): String = buildString {
        append("Referer: https://live.douyin.com/\r\n")
        val cookie = runCatching {
            CookieManager.getInstance().getCookie("https://live.douyin.com")
        }.getOrNull().orEmpty()
        if (cookie.isNotBlank()) append("Cookie: ").append(cookie).append("\r\n")
    }

    /**
     * HLS 直播录制：ffmpeg 持续拉 m3u8，复制音视频轨写成 MPEG-TS。
     * TS 没有 MP4 的 moov 尾部结构，进程被停掉也不会整段作废，停止后再转封装。
     *
     * @return 是否录到了有效数据；调用方取消协程时进程会被 destroy。
     */
    suspend fun recordHls(
        context: Context,
        url: String,
        dest: File,
        onBytes: suspend (Long) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        val bin = locate(context) ?: return@withContext false
        val pb = processBuilder(context, bin) ?: return@withContext false

        runCatching { dest.delete() }
        pb.command(
            bin.absolutePath,
            "-y",
            "-hide_banner",
            "-loglevel", "warning",
            "-user_agent", Http.UA,
            "-headers", liveHeaders(),
            "-i", url,
            "-c", "copy",
            "-f", "mpegts",
            dest.absolutePath
        )
        pb.redirectOutput(ProcessBuilder.Redirect.to(File(context.cacheDir, "ffmpeg_hls.log")))

        val process = runCatching { pb.start() }.getOrNull() ?: return@withContext false
        try {
            while (currentCoroutineContext().isActive && process.isAlive) {
                delay(500)
                if (dest.exists()) onBytes(dest.length())
            }
        } finally {
            process.destroy()
            if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly()
        }
        dest.exists() && dest.length() > 1024
    }
}
