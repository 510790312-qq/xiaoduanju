package app.iduanju.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerGesturesTest {
    @Test
    fun portraitReservesMiddleSixtyPercentForEpisodeSwipe() {
        val portraitEdge = playerAdjustEdgeFraction(isLandscape = false)
        assertEquals(0.20f, portraitEdge, 0.0001f)
        assertEquals(0.60f, 1f - portraitEdge * 2f, 0.0001f)

        val landscapeEdge = playerAdjustEdgeFraction(isLandscape = true)
        assertEquals(0.20f, landscapeEdge, 0.0001f)
        assertEquals(0.60f, 1f - landscapeEdge * 2f, 0.0001f)
    }

    private fun decide(
        offset: Float,
        velocity: Float = 0f,
        hasPrev: Boolean = true,
        hasNext: Boolean = true,
        count: Int = 10,
        nextDrama: Boolean = false,
    ) = episodeSwipeDecision(
        offsetPx = offset,
        velocityYPx = velocity,
        thresholdPx = 200f,
        flickVelocityPx = 1800f,
        flickDistancePx = 84f,
        hasPrev = hasPrev,
        hasNext = hasNext,
        episodeCount = count,
        hasNextDrama = nextDrama,
    )

    @Test
    fun swipeUpPastThresholdIsNextDownIsPrev() {
        assertEquals(EpisodeSwipeAction.Next, decide(-201f))
        assertEquals(EpisodeSwipeAction.Prev, decide(201f))
        assertEquals(EpisodeSwipeAction.None, decide(-200f))
        assertEquals(EpisodeSwipeAction.None, decide(120f))
        assertEquals(EpisodeSwipeAction.None, decide(0f))
    }

    @Test
    fun shortFlickCommitsOnVelocityOnlyWithDistance() {
        assertEquals(EpisodeSwipeAction.Next, decide(-90f, velocity = -2000f))
        assertEquals(EpisodeSwipeAction.Prev, decide(90f, velocity = 2000f))
        // Fast but barely moved, or moved but slow: no accidental switch.
        assertEquals(EpisodeSwipeAction.None, decide(-40f, velocity = -3000f))
        assertEquals(EpisodeSwipeAction.None, decide(-90f, velocity = -900f))
        // Velocity against the drag direction never commits the other way.
        assertEquals(EpisodeSwipeAction.None, decide(-90f, velocity = 3000f))
    }

    @Test
    fun boundariesReportInsteadOfSwitching() {
        assertEquals(EpisodeSwipeAction.FirstBoundary, decide(260f, hasPrev = false))
        assertEquals(EpisodeSwipeAction.LastBoundary, decide(-260f, hasNext = false))
        assertEquals(EpisodeSwipeAction.NextDrama, decide(-260f, hasNext = false, nextDrama = true))
        // A real next episode wins over the recommended drama.
        assertEquals(EpisodeSwipeAction.Next, decide(-260f, hasNext = true, nextDrama = true))
    }

    @Test
    fun singleEpisodeNeverTriggers() {
        assertEquals(EpisodeSwipeAction.None, decide(-400f, hasPrev = false, hasNext = false, count = 1))
        assertEquals(EpisodeSwipeAction.None, decide(400f, hasPrev = false, hasNext = false, count = 1))
        assertEquals(EpisodeSwipeAction.None, decide(-400f, hasPrev = false, hasNext = false, count = 0))
    }

    @Test
    fun rapidRepeatSwipeIsDebounced() {
        assertFalse(episodeSwipeDebounced(nowMs = 10_000L, lastCommitMs = 0L))
        assertTrue(episodeSwipeDebounced(nowMs = 10_300L, lastCommitMs = 10_000L))
        assertFalse(episodeSwipeDebounced(nowMs = 10_700L, lastCommitMs = 10_000L))
        assertFalse(episodeSwipeDebounced(nowMs = 12_000L, lastCommitMs = 10_000L))
    }
}
