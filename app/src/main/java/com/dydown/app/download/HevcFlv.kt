package com.dydown.app.download

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import kotlin.math.roundToInt

/**
 * FLV 视频编码识别 + HEVC 裸流提取。
 *
 * 抖音直播会下发 H.265/HEVC 的 FLV（video codec id = 12），内置的
 * youtubedl-android 0.14.0 带的是 FFmpeg 5.1，FLV 解封装器不认识
 * codec id 12，无法直接转封装；而很多手机播放器也放不了 HEVC。
 *
 * 这里自己解析 FLV 标签：
 *  - 识别视频编码（7 = H.264，12 = HEVC）
 *  - 把 HEVC 的 hvcC 序列头和帧里的 length-prefixed NAL 转成 Annex-B
 * 之后 Ffmpeg 就能用 `-f hevc` 读裸流，并转码成通用的 H.264 MP4。
 */
object HevcFlv {

    data class Info(val fps: Int, val hasAudio: Boolean)

    private val START_CODE = byteArrayOf(0, 0, 0, 1)

    /** 视频编码：7 = H.264，12 = HEVC，0 = 无视频 / 无法识别 */
    fun codecOf(src: File): Int {
        if (!src.exists()) return 0
        val raf = try {
            RandomAccessFile(src, "r")
        } catch (_: Exception) {
            return 0
        }
        try {
            raf.seek(5)
            val dataOffset = u32(raf)  // FLV 头 offset 5-8 的 4 字节，通常是 9
            // DataOffset 之后还有 4 字节 PreviousTagSize0，第一个 tag 从 dataOffset+4 开始
            var pos = dataOffset + 4L
            val length = raf.length()
            while (pos + 11 <= length) {
                raf.seek(pos)
                val type = raf.read()
                val size = u24(raf)
                if (size <= 0 || pos + 11 + size > length) break
                raf.skipBytes(7) // timestamp(3) + extended(1) + streamId(3)
                if (type == 9 && size >= 1) {
                    val codec = raf.read() and 0x0f
                    return if (codec == 7 || codec == 12) codec else 0
                }
                pos += 11L + size + 4L
            }
        } catch (_: Exception) {
            return 0
        } finally {
            runCatching { raf.close() }
        }
        return 0
    }

    /** 是否为 HEVC 编码的 FLV */
    fun isHevc(src: File): Boolean = codecOf(src) == 12

    /**
     * 解析并生成 Annex-B HEVC 裸流；源文件不是 HEVC FLV 时返回 null。
     */
    fun extract(src: File, dest: File): Info? {
        if (!src.exists()) return null
        val raf = try {
            RandomAccessFile(src, "r")
        } catch (_: Exception) {
            return null
        }
        var out: BufferedOutputStream? = null
        try {
            raf.seek(5)
            val dataOffset = u32(raf)                 // FLV 头 4 字节，通常是 9
            var pos = dataOffset + 4L                 // 跳过 PreviousTagSize0
            val length = raf.length()
            var videoCount = 0
            var firstTs = -1L
            var lastTs = -1L
            var hasAudio = false
            var foundHevc = false

            while (pos + 11 <= length) {
                raf.seek(pos)
                val type = raf.read()
                val size = u24(raf)
                if (size <= 0 || pos + 11 + size > length) break
                // timestamp(3) + extended(1) + streamId(3)
                val tsBase = u24(raf).toLong()
                val tsExt = (raf.read() and 0xff).toLong() shl 24
                val ts = tsBase or tsExt
                raf.skipBytes(3)
                val data = ByteArray(size)
                raf.readFully(data)
                pos += 11L + size + 4L                 // 再跳过 PreviousTagSize

                if (type == 8) {
                    hasAudio = true
                    continue
                }
                if (type != 9 || size < 6) continue
                val codec = data[0].toInt() and 0x0f
                if (codec != 12) continue              // 12 = HEVC in FLV
                foundHevc = true
                val packetType = data[1].toInt() and 0xff
                val payload = data.copyOfRange(5, size)
                when (packetType) {
                    0 -> {                             // hvcC 序列头
                        val parameterSets = hvcCToAnnexB(payload)
                        if (parameterSets.isNotEmpty()) {
                            if (out == null) out = BufferedOutputStream(FileOutputStream(dest))
                            out.write(parameterSets)
                        }
                    }
                    1 -> {                             // coded frames
                        val frames = lengthsToAnnexB(payload)
                        if (frames.isNotEmpty()) {
                            if (out == null) out = BufferedOutputStream(FileOutputStream(dest))
                            out.write(frames)
                        }
                    }
                }
                videoCount++
                if (firstTs < 0) firstTs = ts
                lastTs = ts
            }

            out?.flush()
            if (!foundHevc || videoCount < 2 || out == null) return null
            val spanMs = lastTs - firstTs
            val fps = if (spanMs > 0) {
                ((videoCount - 1) * 1000.0 / spanMs).roundToInt().coerceIn(10, 60)
            } else 30
            return Info(fps, hasAudio)
        } catch (_: Exception) {
            return null
        } finally {
            runCatching { out?.close() }
            runCatching { raf.close() }
        }
    }

    private fun u24(raf: RandomAccessFile): Int {
        val a = raf.read() and 0xff
        val b = raf.read() and 0xff
        val c = raf.read() and 0xff
        return (a shl 16) or (b shl 8) or c
    }

    private fun u32(raf: RandomAccessFile): Long {
        val a = raf.read() and 0xff
        val b = raf.read() and 0xff
        val c = raf.read() and 0xff
        val d = raf.read() and 0xff
        return (a.toLong() shl 24) or (b.toLong() shl 16) or
            (c.toLong() shl 8) or d.toLong()
    }

    /**
     * HEVCDecoderConfigurationRecord → Annex-B VPS/SPS/PPS。
     *
     * 标准 hvcC 布局（ISO/IEC 14496-15）：
     *   byte 0..21 配置头；byte 22 = numOfArrays；byte 23 起是数组：
     *     每个数组 = [completeness+NAL type(1)][numNalus(2)]，随后 numNalus 个 [len(2)][NAL]。
     * 之前误把 byte 23 当 numOfArrays、从 byte 24 读数组，偏移一位 →
     * 抖音 2026-12 新样本（byte22=3、byte23=0x20）被读成 32 个数组，参数集提取失败、
     * ffmpeg 报 "PPS id out of range" 转码失败，最终回退成不可播的 FLV。
     */
    private fun hvcCToAnnexB(d: ByteArray): ByteArray {
        if (d.size < 23) return ByteArray(0)
        val arrays = d[22].toInt() and 0xff
        var off = 23
        val result = java.io.ByteArrayOutputStream()
        repeat(arrays) {
            if (off + 3 > d.size) return@repeat
            val count = ((d[off + 1].toInt() and 0xff) shl 8) or (d[off + 2].toInt() and 0xff)
            off += 3
            repeat(count) {
                if (off + 2 > d.size) return@repeat
                val len = ((d[off].toInt() and 0xff) shl 8) or (d[off + 1].toInt() and 0xff)
                off += 2
                if (len <= 0 || off + len > d.size) return@repeat
                result.write(START_CODE)
                result.write(d, off, len)
                off += len
            }
        }
        return result.toByteArray()
    }

    /** FLV HEVC 帧里的 4 字节长度前缀 NAL → Annex-B */
    private fun lengthsToAnnexB(d: ByteArray): ByteArray {
        var off = 0
        val result = java.io.ByteArrayOutputStream()
        while (off + 4 <= d.size) {
            val len = ((d[off].toInt() and 0xff) shl 24) or
                ((d[off + 1].toInt() and 0xff) shl 16) or
                ((d[off + 2].toInt() and 0xff) shl 8) or
                (d[off + 3].toInt() and 0xff)
            off += 4
            if (len <= 0 || off + len > d.size) break
            result.write(START_CODE)
            result.write(d, off, len)
            off += len
        }
        return result.toByteArray()
    }
}
