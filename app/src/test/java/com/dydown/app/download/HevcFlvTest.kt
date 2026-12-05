package com.dydown.app.download

import org.junit.Assert.assertEquals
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
        // Annex-B 必须以 00 00 00 01 起始
        val head = out.readBytes().copyOf(4)
        assertEquals(true, head.contentEquals(byteArrayOf(0, 0, 0, 1)))
        out.delete()
    }
}
