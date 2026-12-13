package app.iduanju.ui.profile

import org.junit.Assert.assertEquals
import org.junit.Test

class SubscriptionDisplayNameTest {

    @Test
    fun `keeps source name when present`() {
        assertEquals("我的订阅源", subscriptionDisplayName("我的订阅源"))
    }

    @Test
    fun `blank name falls back to placeholder not url`() {
        assertEquals("未命名订阅源", subscriptionDisplayName(""))
        assertEquals("未命名订阅源", subscriptionDisplayName("   "))
    }
}
