package com.gpo.pilipala.feature.message

import com.gpo.pilipala.core.net.BiliJson
import com.gpo.pilipala.core.net.asObj
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NotifyMessageParseTest {
    private fun obj(json: String): JsonObject = BiliJson.parseToJsonElement(json).asObj!!

    private val nativeStub: (String) -> Boolean = { u ->
        u.startsWith("bilibili://video/") || u.startsWith("bilibili://space/")
    }

    @Test
    fun parsesReportFeedbackModulesAndJump() {
        val c = obj(
            """
            {
              "title": "举报进展反馈",
              "text": "",
              "modules": [
                {"title": "受理状态", "detail": "已受理"},
                {"title": "受理结果", "detail": "已处理相关内容"}
              ],
              "jump_text": "查看详情",
              "jump_uri": "https://www.bilibili.com/h5/report/detail?id=1"
            }
            """.trimIndent(),
        )
        val card = parseNotifyCard(c, nativeStub)
        assertEquals("举报进展反馈", card.title)
        assertEquals("", card.text)
        assertEquals(
            listOf(NotifyModule("受理状态", "已受理"), NotifyModule("受理结果", "已处理相关内容")),
            card.modules,
        )
        assertEquals(listOf(NotifyJump("查看详情", "https://www.bilibili.com/h5/report/detail?id=1")), card.jumps)
        assertNull(card.cardJump)
        assertEquals("举报进展反馈\n受理状态：已受理\n受理结果：已处理相关内容", card.copyText)
    }

    @Test
    fun handlesNullAndMalformedModulesWithoutStrayColons() {
        assertEquals(NotifyCard("", "", emptyList(), emptyList(), null, ""), parseNotifyCard(null, nativeStub))

        val badModules = obj("""{"title": "通知", "modules": "not-an-array"}""")
        assertEquals(emptyList<NotifyModule>(), parseNotifyCard(badModules, nativeStub).modules)

        val mixed = obj(
            """
            {
              "title": "  登录操作通知 ",
              "text": "   ",
              "modules": [
                null,
                123,
                {},
                {"title": " ", "detail": ""},
                {"title": "仅标签", "detail": null},
                {"title": "", "detail": "仅内容"},
                {"title": "设备", "detail": "Pixel"}
              ]
            }
            """.trimIndent(),
        )
        val card = parseNotifyCard(mixed, nativeStub)
        assertEquals("登录操作通知", card.title)
        assertEquals("", card.text)
        assertEquals(
            listOf(
                NotifyModule("仅标签", ""),
                NotifyModule("", "仅内容"),
                NotifyModule("设备", "Pixel"),
            ),
            card.modules,
        )
        assertEquals("登录操作通知\n仅标签\n仅内容\n设备：Pixel", card.copyText)
    }

    @Test
    fun handlesJumpConfigsSuffixesAndSchemes() {
        val c = obj(
            """
            {
              "title": "多跳转通知",
              "jump_uri_config": {
                "text": "打开页面",
                "web_uri": "//www.bilibili.com/h5/a",
                "android_uri": "bilibili://unsupported/x"
              },
              "jump_uri": "bilibili://unsupported/x",
              "jump_text_2": "   ",
              "jump_uri_2": "bilibili://browser/?url=https%3A%2F%2Fwww.bilibili.com%2Fh5%2Fb%3Fq%3D1%2B2&from=im",
              "jump_text_3": "看视频",
              "jump_uri_3": "bilibili://video/170001"
            }
            """.trimIndent(),
        )
        val card = parseNotifyCard(c, nativeStub)
        assertEquals(
            listOf(
                NotifyJump("打开页面", "https://www.bilibili.com/h5/a"),
                NotifyJump("查看详情", "https://www.bilibili.com/h5/b?q=1+2"),
                NotifyJump("看视频", "bilibili://video/170001"),
            ),
            card.jumps,
        )
        assertNull(card.cardJump)
    }

    @Test
    fun rejectsUnsafeAndUnroutableSchemes() {
        assertNull(normalizeNotifyUri("", nativeStub))
        assertNull(normalizeNotifyUri("   ", nativeStub))
        assertNull(normalizeNotifyUri("https://", nativeStub))
        assertNull(normalizeNotifyUri("///bad", nativeStub))
        assertNull(normalizeNotifyUri("javascript:alert(1)", nativeStub))
        assertNull(normalizeNotifyUri("file:///etc/passwd", nativeStub))
        assertNull(normalizeNotifyUri("intent://scan/#Intent;end", nativeStub))
        assertNull(normalizeNotifyUri("bilibili://im/chat/123", nativeStub))
        assertNull(normalizeNotifyUri("bilibili://browser/?url=javascript%3Aalert(1)", nativeStub))
        assertEquals("https://example.com/a", normalizeNotifyUri("HTTPS://example.com/a", nativeStub))
        assertEquals("http://example.com/a", normalizeNotifyUri("HTTP://example.com/a", nativeStub))
    }

    @Test
    fun emptyInlineLinkFallsBackToJumpUrl() {
        val c = obj(
            """
            {
              "title": "提示",
              "text": "请查看#{详情}{\"\"}",
              "jump_url": "https://www.bilibili.com/h5/fallback"
            }
            """.trimIndent(),
        )
        val card = parseNotifyCard(c, nativeStub)
        assertEquals("请查看详情", card.text)
        assertEquals("https://www.bilibili.com/h5/fallback", card.cardJump)
    }

    @Test
    fun sessionIdentityFallbackOrder() {
        val officialId = 844424930131964L
        val sessionWithAccount = obj(
            """
            {
              "account_info": {"name": "社区中心", "pic_url": "https://i0.hdslb.com/a.png"},
              "group_name": "群名",
              "group_cover": "https://i0.hdslb.com/g.png"
            }
            """.trimIndent(),
        )
        // User card wins when non-blank.
        assertEquals(
            "UP主小助手" to "https://u.png",
            resolveSessionIdentity(officialId, MsgUser(officialId, "UP主小助手", "https://u.png"), sessionWithAccount),
        )
        // Whitespace-only user card falls through to account_info.
        assertEquals(
            "社区中心" to "https://i0.hdslb.com/a.png",
            resolveSessionIdentity(officialId, MsgUser(officialId, "  ", " "), sessionWithAccount),
        )
        // Null/blank account_info falls through to group_name / group_cover.
        val groupOnly = obj("""{"account_info": {"name": " ", "pic_url": ""}, "group_name": "测试群", "group_cover": "https://g.png"}""")
        assertEquals("测试群" to "https://g.png", resolveSessionIdentity(100L, null, groupOnly))
        // All blank falls back to 系统消息 for official IDs and raw ID otherwise.
        val empty = obj("""{"account_info": null}""")
        assertEquals("系统消息" to "", resolveSessionIdentity(officialId, null, empty))
        assertEquals("12345" to "", resolveSessionIdentity(12345L, null, empty))
    }
}
