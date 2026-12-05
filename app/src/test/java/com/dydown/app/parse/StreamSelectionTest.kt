package com.dydown.app.parse

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 直播选流回归测试：抖音同页会下发 only_audio=1 的纯音频 FLV，
 * 不能让它抢走 _or4 视频流；只有纯音频 FLV + HLS 时应回落到 HLS。
 */
class StreamSelectionTest {

    private fun html(flvJson: String): String = """
        <html><script>
        window.__DATA__ = {"room":{"id_str":"7715450333832743715","status":2,
        "title":"测试直播间","nickname":"测试主播",
        "cover":{"url_list":["https://p3.douyinpic.com/cover.jpg"]}},
        "stream_url":{"flv_pull_url":{$flvJson}}};
        </script></html>
    """.trimIndent()

    @Test
    fun `prefers video flv over audio only flv`() {
        val page = html(
            """
            "FULL_HD1":"http://pull-flv-h11.douyincdn.com/stage/stream-1_or4.flv?expire=1&sign=a",
            "AUDIO":"http://pull-flv-h11.douyincdn.com/stage/stream-1.flv?expire=1&only_audio=1&sign=b"
            """.trimIndent()
        )
        val info = LivePageParser.parse(page, LiveTarget("825389443220", "1", "https://live.douyin.com/1"))
        assertTrue("应选中 _or4 视频流", info.flv!!.contains("_or4.flv"))
        assertFalse("不能选中纯音频流", StreamUrl.isAudioOnly(info.flv!!))
    }

    @Test
    fun `falls back to hls when only audio flv exists`() {
        val page = html(
            """
            "AUDIO":"http://pull-flv-h11.douyincdn.com/stage/stream-1.flv?expire=1&only_audio=1&sign=b"
            """.trimIndent()
        ).replace(
            "\"flv_pull_url\":{",
            "\"hls_pull_url_map\":{\"FULL_HD1\":\"http://pull-hls-h11.douyincdn.com/stage/stream-1_or4.m3u8?expire=1&sign=c\"}," +
                "\"flv_pull_url\":{"
        )
        val info = LivePageParser.parse(page, LiveTarget("825389443220", "1", "https://live.douyin.com/1"))
        assertNull("纯音频 FLV 不应作为视频源返回", info.flv)
        assertTrue("应回落到 HLS", info.hls!!.contains(".m3u8"))
    }
}
