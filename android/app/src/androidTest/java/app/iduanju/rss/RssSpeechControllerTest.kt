package app.iduanju.rss

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RssSpeechControllerTest {
    @Test
    fun initializationFailureIsQuietUntilUserStarts() {
        val controller = RssSpeechController(InstrumentationRegistry.getInstrumentation().targetContext)
        try {
            Thread.sleep(300)
            org.junit.Assert.assertNull(controller.error)
        } finally {
            controller.close()
        }
    }

    @Test
    fun startsPausesAndStops() {
        val controller = RssSpeechController(InstrumentationRegistry.getInstrumentation().targetContext)
        try {
            controller.play("你好，这是一段 RSS 朗读测试。")
            assertTrue(controller.playing || controller.error != null)
            controller.pause()
            assertFalse(controller.playing)
            controller.stop()
            assertFalse(controller.playing)
        } finally {
            controller.close()
        }
    }
}
