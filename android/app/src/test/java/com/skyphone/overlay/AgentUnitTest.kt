package com.skyphone.overlay

import com.skyphone.overlay.agent.Humanizer
import com.skyphone.overlay.agent.LocalRoute
import com.skyphone.overlay.agent.LocalRouter
import com.skyphone.overlay.agent.SafetyGuard
import com.skyphone.overlay.agent.ScreenFormatter
import com.skyphone.overlay.agent.ToolCallAccumulator
import com.skyphone.overlay.agent.UiNode
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class AgentUnitTest {
    @Test
    fun localRouterHandlesInstantCommands() {
        assertEquals(LocalRoute.Key("back"), LocalRouter.parse("请帮我返回上一页"))
        assertEquals(LocalRoute.Key("home"), LocalRouter.parse("回到桌面吧"))
        assertEquals(LocalRoute.Scroll("down"), LocalRouter.parse("往下翻"))
        assertEquals(LocalRoute.Stop, LocalRouter.parse("停下"))
        assertEquals(LocalRoute.OpenApp("微信"), LocalRouter.parse("打开微信"))
        assertEquals(LocalRoute.OpenApp("今日头条"), LocalRouter.parse("打开今日头条"))
        val mixed = LocalRouter.parse("打开微信然后给张三发消息")
        assertTrue(mixed is LocalRoute.OpenAppThen)
        assertEquals("微信", (mixed as LocalRoute.OpenAppThen).app)
        assertEquals(LocalRoute.None, LocalRouter.parse("给张三发微信说我晚点到"))
    }

    @Test
    fun safetyGuardBlocksDeleteModifyAndMoney() {
        assertEquals(SafetyGuard.Risk.DATA_CHANGE, SafetyGuard.assessTap("删除", ""))
        assertEquals(SafetyGuard.Risk.DATA_CHANGE, SafetyGuard.assessTap("确定", "确定要删除这张照片吗？"))
        assertEquals(SafetyGuard.Risk.MONEY, SafetyGuard.assessTap("立即付款", ""))
        assertEquals(SafetyGuard.Risk.SYSTEM, SafetyGuard.assessTap("卸载", ""))
        assertEquals(SafetyGuard.Risk.NONE, SafetyGuard.assessTap("发送", "正在聊天"))
        assertEquals(SafetyGuard.Risk.NONE, SafetyGuard.assessTap("确定", "已保存到相册"))
    }

    @Test
    fun toolCallAccumulatorStreamsInOrder() {
        val acc = ToolCallAccumulator()
        val c1 = JSONObject().put("choices", JSONArray().put(JSONObject().put("delta", JSONObject()
            .put("tool_calls", JSONArray().put(JSONObject().put("index", 0).put("id", "c1")
                .put("function", JSONObject().put("name", "tap").put("arguments", "{\"id\":")))))))
        assertTrue(acc.feed(c1).isEmpty())

        val c2 = JSONObject().put("choices", JSONArray().put(JSONObject().put("delta", JSONObject()
            .put("tool_calls", JSONArray().put(JSONObject().put("index", 0)
                .put("function", JSONObject().put("arguments", "3}")))))))
        assertTrue(acc.feed(c2).isEmpty())

        val c3 = JSONObject().put("choices", JSONArray().put(JSONObject().put("delta", JSONObject()
            .put("tool_calls", JSONArray().put(JSONObject().put("index", 1).put("id", "c2")
                .put("function", JSONObject().put("name", "finish").put("arguments", "{\"summary\":\"ok\"}")))))))
        val emitted = acc.feed(c3)
        assertEquals(1, emitted.size)
        assertEquals("tap", emitted[0].name)
        assertEquals(3, emitted[0].args.getInt("id"))

        val tail = acc.finish()
        assertEquals(1, tail.size)
        assertEquals("finish", tail[0].name)
    }

    @Test
    fun humanizerStaysInsideNodeBoundsAndDetectsWeChat() {
        val h = Humanizer(Random(42))
        assertTrue(h.isSensitive("com.tencent.mm"))
        assertFalse(h.isSensitive("com.android.settings"))
        val node = UiNode(1, "Button", "发送", 800, 1800, 1000, 1900, clickable = true)
        repeat(20) {
            val (x, y) = h.tapPoint(node, human = true)
            assertTrue(x in 800f..1000f)
            assertTrue(y in 1800f..1900f)
        }
    }

    @Test
    fun screenFormatterNormalizesToPerMille() {
        val text = ScreenFormatter.format(
            "com.tencent.mm", 1080, 2400,
            listOf(UiNode(1, "Button", "发送", 540, 1200, 1080, 1400, clickable = true)),
        )
        assertTrue(text.contains("[1] Button \"发送\" (750,541) c"))
    }
}
