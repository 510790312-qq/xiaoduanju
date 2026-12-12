package app.iduanju.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileTapCounterTest {

    @Test
    fun `fifth tap within window triggers`() {
        val c = ProfileTapCounter()
        // 含切到「我的」的那一下：共 5 下，第 5 下才触发。
        assertFalse(c.onProfileTap(0))
        assertFalse(c.onProfileTap(400))
        assertFalse(c.onProfileTap(800))
        assertFalse(c.onProfileTap(1_200))
        assertTrue(c.onProfileTap(1_600))
    }

    @Test
    fun `timeout restarts counting from current tap`() {
        val c = ProfileTapCounter()
        repeat(4) { assertFalse(c.onProfileTap(it * 400L)) }
        // 距第一下超过 3 秒：这一一下算新一轮的第 1 下，不触发。
        assertFalse(c.onProfileTap(3_001))
        assertFalse(c.onProfileTap(3_400))
        assertFalse(c.onProfileTap(3_800))
        assertFalse(c.onProfileTap(4_200))
        assertTrue(c.onProfileTap(4_600))
    }

    @Test
    fun `reset on other tab clears count`() {
        val c = ProfileTapCounter()
        repeat(4) { assertFalse(c.onProfileTap(it * 300L)) }
        c.reset() // 点了其他底部模块
        repeat(4) { assertFalse(c.onProfileTap(1_500 + it * 300L)) }
        assertTrue(c.onProfileTap(2_700))
    }

    @Test
    fun `after trigger counting restarts for toggling back`() {
        val c = ProfileTapCounter()
        repeat(4) { assertFalse(c.onProfileTap(it * 300L)) }
        assertTrue(c.onProfileTap(1_200))
        // 触发后清零：再连点 5 下才再次触发（关回去），中间不误触发。
        repeat(4) { assertFalse(c.onProfileTap(1_500 + it * 300L)) }
        assertTrue(c.onProfileTap(2_700))
    }
}
