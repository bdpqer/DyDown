package com.dydown.app.parse

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 分享链接分类回归测试。
 *
 * 抖音 2026-12 改版：分享链接（无论主页还是视频）都会带 sec_uid 参数，
 * 旧版 classifyUrl 把 sec_uid 判断放在 video/note 路径之前，
 * 导致所有视频链接被误判成 USER，解析页直接报「这是主页链接，请到批量页」。
 */
class LinkResolverTest {

    @Test
    fun videoWithSecUidIsVideo() {
        // 核心回归：带 sec_uid 的单视频链接必须识别为 VIDEO
        assertEquals(
            LinkKind.VIDEO,
            LinkResolver.classifyUrl("https://www.iesdouyin.com/share/video/7381234567890123456/?sec_uid=MS4wLjABAAAAxxx&from_ssr=1")
        )
        assertEquals(
            LinkKind.VIDEO,
            LinkResolver.classifyUrl("https://www.douyin.com/video/7381234567890123456?sec_uid=MS4wLjABAAAAxxx")
        )
    }

    @Test
    fun galleryWithSecUidIsGallery() {
        assertEquals(
            LinkKind.GALLERY,
            LinkResolver.classifyUrl("https://www.iesdouyin.com/share/note/7381234567890123456/?sec_uid=MS4wLjABAAAAxxx")
        )
    }

    @Test
    fun homepageWithSecUidIsUser() {
        // 主页仍须识别为 USER（iesdouyin 新域名 + 老 douyin.com 路径）
        assertEquals(
            LinkKind.USER,
            LinkResolver.classifyUrl("https://www.iesdouyin.com/share/user/MS4wLjABAAAA50vT0PCz5s9kKti-7376otzF0ncfV6MNYCUeaS3iO8prQU6FO7WHHU-dS_RkH1RS?sec_uid=MS4wLjABAAAA50vT0PCz5s9kKti-7376otzF0ncfV6MNYCUeaS3iO8prQU6FO7WHHU-dS_RkH1RS&from_ssr=1")
        )
        assertEquals(
            LinkKind.USER,
            LinkResolver.classifyUrl("https://www.douyin.com/user/MS4wLjABAAAA50vT0PCz5s9kKti-7376otzF0ncfV6MNYCUeaS3iO8prQU6FO7WHHU-dS_RkH1RS")
        )
    }

    @Test
    fun videoIdWinsOverSecUid() {
        // 作品 ID 不能被 sec_uid 参数抢走
        assertEquals(
            "7381234567890123456",
            LinkResolver.idFromUrl("https://www.douyin.com/video/7381234567890123456?sec_uid=MS4wLjABAAAAxxx")
        )
    }

    @Test
    fun shortLinkTextExtraction() {
        assertEquals(
            "https://v.douyin.com/hoAbuY_x7M4/",
            LinkResolver.firstUrl("8.72 复制打开抖音，看看【无语的作品】 https://v.douyin.com/hoAbuY_x7M4/ 复制此链接")
        )
    }
}
