package app.iduanju.plugin

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginAutoRefreshTest {
    private val sixHours = PluginStore.AUTO_REFRESH_SUBS_INTERVAL_MS
    private val baseNow = 1_800_000_000_000L

    @Test
    fun gateHonorsEnabledSubscriptionsInFlightAndSixHourInterval() {
        // First run (never refreshed before): triggers immediately.
        assertTrue(
            PluginStore.shouldAutoRefreshSubscriptions(
                enabled = true,
                hasSubscriptions = true,
                inFlight = false,
                lastRefreshAtMs = 0L,
                nowMs = baseNow,
            ),
        )
        // Disabled toggle blocks refresh.
        assertFalse(
            PluginStore.shouldAutoRefreshSubscriptions(
                enabled = false,
                hasSubscriptions = true,
                inFlight = false,
                lastRefreshAtMs = 0L,
                nowMs = baseNow,
            ),
        )
        // Empty subscriptions blocks refresh.
        assertFalse(
            PluginStore.shouldAutoRefreshSubscriptions(
                enabled = true,
                hasSubscriptions = false,
                inFlight = false,
                lastRefreshAtMs = 0L,
                nowMs = baseNow,
            ),
        )
        // In-flight guard blocks concurrent refresh.
        assertFalse(
            PluginStore.shouldAutoRefreshSubscriptions(
                enabled = true,
                hasSubscriptions = true,
                inFlight = true,
                lastRefreshAtMs = 0L,
                nowMs = baseNow,
            ),
        )
        // 1ms short of 6 hours: skip.
        assertFalse(
            PluginStore.shouldAutoRefreshSubscriptions(
                enabled = true,
                hasSubscriptions = true,
                inFlight = false,
                lastRefreshAtMs = baseNow - (sixHours - 1L),
                nowMs = baseNow,
            ),
        )
        // Exactly 6 hours elapsed: allow.
        assertTrue(
            PluginStore.shouldAutoRefreshSubscriptions(
                enabled = true,
                hasSubscriptions = true,
                inFlight = false,
                lastRefreshAtMs = baseNow - sixHours,
                nowMs = baseNow,
            ),
        )
        // Backward clock skew: skip.
        assertFalse(
            PluginStore.shouldAutoRefreshSubscriptions(
                enabled = true,
                hasSubscriptions = true,
                inFlight = false,
                lastRefreshAtMs = baseNow + 60_000L,
                nowMs = baseNow,
            ),
        )
    }
}
