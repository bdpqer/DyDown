package com.dydown.app.parse

/**
 * 直播流地址判别。
 *
 * 抖音直播页除了正常的视频流，还会下发一条 `only_audio=1` 的纯音频流
 * （用于后台播放/听直播等场景）。这条地址的路径同样以 .flv 结尾，
 * 如果按「档位 + 长度」直接挑，很容易被误选，录出来就只有声音没有画面。
 *
 * 参考实测地址：
 *   .../stage/stream-697014663959282521.flv?...&only_audio=1&...
 * 同一页面里另有 `_or4.flv` / `_sd.flv` 等带视频的地址。
 */
object StreamUrl {

    private val onlyAudio = Regex(
        """[?&](?:only_audio|audio_only)=(?:1|true)(?:&|$)""",
        RegexOption.IGNORE_CASE
    )

    /** 是否为纯音频流（不能用于视频录制） */
    fun isAudioOnly(url: String): Boolean {
        // 兼容 JSON/HTML 转义后的 &amp; / \u0026，避免参数分隔符认不出来
        val u = url.replace("&amp;", "&", ignoreCase = true)
            .replace("\\" + "u0026", "&", ignoreCase = true)
        return onlyAudio.containsMatchIn(u)
    }
}
