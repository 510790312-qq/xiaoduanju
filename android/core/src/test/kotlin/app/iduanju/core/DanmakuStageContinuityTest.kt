package app.iduanju.core

import app.iduanju.core.hongguo.DanmakuLayout
import app.iduanju.core.hongguo.DanmakuStageContinuity
import app.iduanju.core.hongguo.HGDanmaku
import app.iduanju.core.hongguo.HGDanmakuClient
import app.iduanju.core.hongguo.HGDanmakuResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DanmakuStageContinuityTest {
    @Test
    fun nextStageOffsetAdvancesMonotonically() {
        assertEquals(60.0, DanmakuStageContinuity.nextStageOffset(0.0, 60.0, 59.8), 1e-6)
        // If interpolated clock slightly overshot announced duration, never step backwards.
        assertEquals(60.25, DanmakuStageContinuity.nextStageOffset(0.0, 60.0, 60.25), 1e-6)
        assertEquals(125.0, DanmakuStageContinuity.nextStageOffset(60.0, 65.0, 124.5), 1e-6)
    }

    @Test
    fun carryOverCapturesOnlyInFlightAndPreventsOverlapAcrossBoundary() {
        val screen = 400f
        val font = 16f
        val duration = 8.5
        val ep1Items = listOf(
            HGDanmaku(time = 10.0, text = "早早结束的弹幕"),
            HGDanmaku(time = 59.4, text = "跨集正在飞行的弹幕一条"),
            HGDanmaku(time = 65.0, text = "未来弹幕"),
        )
        val ep1Placed = DanmakuLayout.layout(ep1Items, rows0 = 4, screen = screen, font = font, duration = duration, likesPriority = true)
        val (active, tails) = DanmakuStageContinuity.captureActiveCarryOver(
            placed = ep1Placed,
            stageTime = 60.0,
            duration = duration,
            rows0 = 4,
            screen = screen,
        )
        assertEquals(1, active.size)
        assertEquals("跨集正在飞行的弹幕一条", active.first().text)
        val occupiedLane = active.first().lane
        val clearAt = DanmakuStageContinuity.laneTailClearAt(tails)[occupiedLane]
        assertTrue("lane should still be occupied past boundary 60.0s", clearAt > 60.0)

        // Ep 2 starts at stageOffset = 60.0s with an immediate comment at item.time = 0.0s (even with high likes!).
        val ep2Items = listOf(
            HGDanmaku(time = 0.0, text = "第二集开头高赞弹幕", likes = 999),
            HGDanmaku(time = 4.0, text = "四秒后轨道已畅通"),
        )
        val ep2Placed = DanmakuLayout.layout(
            items = ep2Items,
            rows0 = 2,
            screen = screen,
            font = font,
            duration = duration,
            likesPriority = true,
            timeOffset = 60.0,
            initialLaneTails = tails,
        )
        assertEquals(2, ep2Placed.size)
        val ep2Start = ep2Placed.first { it.text == "第二集开头高赞弹幕" }
        assertEquals(60.0, ep2Start.stageTime, 1e-6)
        assertTrue("ep2 t=0 comment must pick a non-overlapping lane instead of occupied lane $occupiedLane", ep2Start.lane != occupiedLane)

        val ep2Later = ep2Placed.first { it.text == "四秒后轨道已畅通" }
        assertEquals(64.0, ep2Later.stageTime, 1e-6)
        assertTrue(ep2Later.lane in 0 until 2)

        // Single-lane stress test: carry-over blocks t=0 high-liked comment (cannot evict gliding ep1 comment),
        // then allows the t=4.0 comment once ep1 tail has cleared.
        val singleLaneEp1 = DanmakuLayout.layout(
            listOf(HGDanmaku(time = 59.4, text = "单轨飞行中弹幕")),
            rows0 = 1,
            screen = screen,
            font = font,
            duration = duration,
            likesPriority = true,
        )
        val (_, singleTails) = DanmakuStageContinuity.captureActiveCarryOver(singleLaneEp1, 60.0, duration, 1, screen)
        val singleLaneEp2 = DanmakuLayout.layout(
            items = listOf(
                HGDanmaku(time = 0.0, text = "会被阻挡不重叠", likes = 999),
                HGDanmaku(time = 4.0, text = "清空后立即入场"),
            ),
            rows0 = 1,
            screen = screen,
            font = font,
            duration = duration,
            likesPriority = true,
            timeOffset = 60.0,
            initialLaneTails = singleTails,
        )
        assertEquals(listOf("清空后立即入场"), singleLaneEp2.map { it.text })
        assertEquals(0, singleLaneEp2[0].lane)
        assertEquals(64.0, singleLaneEp2[0].stageTime, 1e-6)
    }

    @Test
    fun progressiveFetchDeliversPageOneBeforeCompletionAndCaches() {
        var calls = 0
        val client = HGDanmakuClient { "1111111111111111111" to "2222222222222222222" }
        client.fixture = { _ ->
            calls++
            if (calls == 1) {
                """{"code":0,"data":{"extra":{"next_query_danmaku_list_time":"10000"},"common_list_info":{"has_more":true},"data_list":[{"comment":{"common":{"group_id":"77","status":1,"content":{"text":"第一页弹幕"}},"expand":{"offset_time":1000},"stat":{"digg_count":1}}}]}}"""
            } else {
                """{"code":0,"data":{"extra":{"next_query_danmaku_list_time":"0"},"common_list_info":{"has_more":false},"data_list":[{"comment":{"common":{"group_id":"77","status":1,"content":{"text":"第二页弹幕"}},"expand":{"offset_time":12000},"stat":{"digg_count":2}}}]}}"""
            }
        }
        val partials = ArrayList<HGDanmakuResult>()
        val finalResult = client.fetch("12345", "77", onPartial = { partials.add(it) })
        assertEquals(1, partials.size)
        assertEquals(listOf("第一页弹幕"), partials[0].items.map { it.text })
        assertEquals(listOf("第一页弹幕", "第二页弹幕"), finalResult.items.map { it.text })

        val cached = client.peekCached("12345", "77")
        assertNotNull(cached)
        assertEquals(2, cached!!.items.size)
    }
}
