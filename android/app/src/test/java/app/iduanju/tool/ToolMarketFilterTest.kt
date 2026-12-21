package app.iduanju.tool

import app.iduanju.ui.tool.toolMarketMatches
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolMarketFilterTest {
    @Test
    fun matchesToolMetadataAndSubscription() {
        assertTrue(toolMarketMatches("隐私", "隐私查询", "com.example", "IP 查询", "工具订阅"))
        assertTrue(toolMarketMatches("订阅", "其他", "com.example", "", "工具订阅"))
        assertFalse(toolMarketMatches("不存在", "隐私查询", "com.example", "IP 查询", "工具订阅"))
        assertTrue(toolMarketMatches("", "任意", "", "", ""))
    }
}
