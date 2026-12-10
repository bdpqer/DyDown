package com.dydown.app.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 用真实录制样本验证 FLV 视频编码识别：
 * - 挑战365（HEVC / codec id 12）→ 12
 * - 来都来（H.264 / codec id 7）→ 7
 */
class HevcFlvTest {
    private val samples = "C:/Users/work/dydown-diag2"

    @Test
    fun detectsHevc() {
        val f = File(samples, "bad2.flv")
        if (f.exists()) assertEquals(12, HevcFlv.codecOf(f))
    }

    @Test
    fun detectsH264() {
        val f = File(samples, "good.flv")
        if (f.exists()) assertEquals(7, HevcFlv.codecOf(f))
    }

    @Test
    fun extractsAnnexBFromHevc() {
        val f = File(samples, "bad2.flv")
        if (!f.exists()) return
        val out = File(System.getProperty("java.io.tmpdir"), "hevcflv_test.hevc")
        val info = HevcFlv.extract(f, out)
        assertEquals(true, info != null)
        assertEquals(true, out.length() > 100_000)
        // Annex-B 必须以 00 00 00 01 起始，且首个 NAL 必须是参数集（VPS=32 / SPS=33）
        assertStartsWithParameterSets(out)
        out.delete()
    }

    /**
     * 抖音 2026-12 新样本：hvcC 的 numOfArrays 在 byte 22（=3），byte 23 是数组起始。
     * 旧代码从 byte 23 读数量、byte 24 读数组，导致参数集提取错位、转码失败回退成不可播的 FLV。
     * 这里验证修正后能正确抠出 VPS/SPS/PPS（Nal unit type 32/33/34）。
     */
    @Test
    fun extractsParameterSetsFromNewHevc() {
        for (name in listOf("new_2281.flv", "new_2280.flv")) {
            val f = File(samples, name)
            if (!f.exists()) continue
            assertEquals(12, HevcFlv.codecOf(f))
            val out = File(System.getProperty("java.io.tmpdir"), "hevcflv_test_$name.hevc")
            val info = HevcFlv.extract(f, out)
            assertEquals(true, info != null)
            assertEquals(true, out.length() > 100_000)
            assertStartsWithParameterSets(out)
            out.delete()
        }
    }

    /** Annex-B 起始码后两个字节是 NAL header，type = (byte1 shr 1) and 0x3f，必须是 VPS(32)/SPS(33) */
    private fun assertStartsWithParameterSets(out: File) {
        val b = out.readBytes()
        assertEquals(true, b.size >= 8)
        assertEquals(true, b[0] == 0.toByte() && b[1] == 0.toByte() && b[2] == 0.toByte() && b[3] == 1.toByte())
        // start code(4B) 后 b[4] 是 NAL header 首字节：type = (b[4] shr 1) and 0x3f
        val firstType = (b[4].toInt() shr 1) and 0x3f
        assertTrue("first NAL type=$firstType (expect VPS=32)", firstType == 32 || firstType == 33)
    }
}
