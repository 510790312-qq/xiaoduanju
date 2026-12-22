package app.iduanju.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QingSourceTest {
    @Test fun builtinSevenLines() {
        val lines = QingSourceStore.builtinLines()
        assertEquals(7, lines.size)
        assertEquals(listOf("kw", "kg", "wy", "tx", "qs", "bili", "mg"), lines.map { it.platform })
        assertTrue(lines.all { it.enabled })
    }

    @Test fun parseQingConfigWithHeaderComments() {
        val raw = """
            // 青听音源配置
            {"lines":[
              {"id":"a","name":"小窝源","searchApi":"kw","detailApi":"kw","levels":["128k","flac"],"enabled":true},
              {"id":"b","name":"小Q源","searchApi":"tx","detailApi":"tx","enabled":false}
            ]}
        """.trimIndent()
        val lines = QingSourceStore.parseQingConfig(raw)
        assertEquals(2, lines.size)
        assertEquals("kw", lines[0].platform)
        assertEquals(listOf("128k", "flac"), lines[0].levels)
        assertEquals(false, lines[1].enabled)
        assertEquals("qing", QingSourceStore.detectImportKind(raw))
    }

    @Test fun publicChartPlatformsFromImported() {
        // 只导入青听全线路：按可直连平台出公开榜单，不整页空。
        assertEquals(listOf("wy", "tx", "kg"),
            MusicProviderHub.publicChartPlatforms(setOf("kw", "kg", "wy", "tx", "qs", "bili", "mg")))
        assertEquals(listOf("wy"), MusicProviderHub.publicChartPlatforms(setOf("wy")))
        // 导入平台都不可直连时退回全平台公开榜单。
        assertEquals(listOf("wy", "tx", "kg"),
            MusicProviderHub.publicChartPlatforms(setOf("kw", "qs", "bili")))
        assertEquals(listOf("wy", "tx", "kg"),
            MusicProviderHub.publicChartPlatforms(emptySet()))
    }

    @Test fun searchChipsQingFirstThenAllSources() {
        val chips = buildQingSearchChips(
            qingLines = QingSourceStore.builtinLines(),
            statuses = emptyMap(),
            plugins = listOf("p1" to "插件甲"),
            musicFree = listOf("m1" to "MF甲"),
            lx = listOf("l1" to "洛雪甲"),
        )
        assertEquals(
            listOf("小窝源", "小狗源", "小云源", "小Q源", "汽水源", "哔哩哔哩", "小粉源",
                "插件甲", "MF甲", "洛雪甲"),
            chips.map { it.name })
        assertTrue(chips.take(7).all { it.id.startsWith("qing:") })
    }

    @Test fun detectKinds() {
        assertEquals("lx", QingSourceStore.detectImportKind("lx.on(EVENT_NAMES.request, () => {})"))
        assertEquals("musicfree", QingSourceStore.detectImportKind("""{"plugins":[]}"""))
        assertEquals("unknown", QingSourceStore.detectImportKind("hello"))
    }
}
