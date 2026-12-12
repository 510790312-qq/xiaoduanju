package app.iduanju.ui.category

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CategoryFilterGenreTest {
    @Test fun fewShortGenresUseEqualSegments() {
        assertTrue(filterGenreFitsEqualSegments(listOf("全部", "短剧", "漫剧", "AI剧"), 300f, 1f))
    }

    @Test fun manyGenresFallBackToScrollingSlider() {
        assertFalse(filterGenreFitsEqualSegments(List(9) { "剧种$it" }, 300f, 1f))
    }

    @Test fun longLabelsDoNotGetCroppedByEqualSlots() {
        assertFalse(filterGenreFitsEqualSegments(listOf("全部", "都市情感短剧", "古装穿越漫剧", "悬疑推理剧", "科幻末世剧"), 300f, 1f))
        // 同一组在平板宽度放得下，仍用整行等宽滑块。
        assertTrue(filterGenreFitsEqualSegments(listOf("全部", "都市情感短剧", "古装穿越漫剧", "悬疑推理剧", "科幻末世剧"), 700f, 1f))
    }

    @Test fun largeFontPushesBorderlineRowToScrolling() {
        val labels = listOf("全部", "短剧", "漫剧", "AI剧", "真人剧", "互动剧")
        assertTrue(filterGenreFitsEqualSegments(labels, 340f, 1f))
        assertFalse(filterGenreFitsEqualSegments(labels, 340f, 1.4f))
    }

    @Test fun emptyOrUnmeasuredNeverFits() {
        assertFalse(filterGenreFitsEqualSegments(emptyList(), 300f, 1f))
        assertFalse(filterGenreFitsEqualSegments(listOf("全部"), 0f, 1f))
    }
}
