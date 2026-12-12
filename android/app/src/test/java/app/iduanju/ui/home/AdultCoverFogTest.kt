package app.iduanju.ui.home

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdultCoverFogTest {

    @Test
    fun `adult source fogged when eye closed by default`() {
        assertTrue(AdultCoverFog.fogged(adultSource = true, eyeOpen = false))
    }

    @Test
    fun `adult source clear when eye open`() {
        assertFalse(AdultCoverFog.fogged(adultSource = true, eyeOpen = true))
    }

    private val adultCms = setOf("adultsite")
    private val adultPlugins = setOf("com.example.adult")

    @Test
    fun `huangguo series always adult`() {
        assertTrue(AdultCoverFog.isAdultSeries("huangguo:video:abc", emptySet(), emptySet()))
        assertTrue(AdultCoverFog.foggedSeries("huangguo:ai:xyz", emptySet(), emptySet(), eyeOpen = false))
        assertFalse(AdultCoverFog.foggedSeries("huangguo:ai:xyz", emptySet(), emptySet(), eyeOpen = true))
    }

    @Test
    fun `cms and plugin series adult only when source marked adult`() {
        assertTrue(AdultCoverFog.isAdultSeries("cms:adultsite:123", adultCms, adultPlugins))
        assertFalse(AdultCoverFog.isAdultSeries("cms:normalsite:123", adultCms, adultPlugins))
        assertTrue(AdultCoverFog.isAdultSeries("plugin:com.example.adult:aGVsbG8", adultCms, adultPlugins))
        assertFalse(AdultCoverFog.isAdultSeries("plugin:com.example.normal:aGVsbG8", adultCms, adultPlugins))
    }

    @Test
    fun `hongguo tvbox tg and bare ids never adult`() {
        for (sid in listOf("123456", "tvb:uid:42", "tvl:uid", "tg:chan:1", "direct:http://x", "")) {
            assertFalse(sid, AdultCoverFog.isAdultSeries(sid, adultCms, adultPlugins))
            assertFalse(sid, AdultCoverFog.foggedSeries(sid, adultCms, adultPlugins, eyeOpen = false))
        }
    }

    @Test
    fun `eye open clears every adult path`() {
        for (sid in listOf("huangguo:video:a", "cms:adultsite:1", "plugin:com.example.adult:x")) {
            assertFalse(sid, AdultCoverFog.foggedSeries(sid, adultCms, adultPlugins, eyeOpen = true))
        }
    }

    @Test
    fun `normal source never fogged`() {
        assertFalse(AdultCoverFog.fogged(adultSource = false, eyeOpen = false))
        assertFalse(AdultCoverFog.fogged(adultSource = false, eyeOpen = true))
    }
}
