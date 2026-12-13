package app.iduanju.ui.theme

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeCustomizationTest {

    private fun assertColorEquals(expected: Color, actual: Color, what: String) {
        assertEquals("$what red", expected.red, actual.red, 0.004f)
        assertEquals("$what green", expected.green, actual.green, 0.004f)
        assertEquals("$what blue", expected.blue, actual.blue, 0.004f)
        assertEquals("$what alpha", expected.alpha, actual.alpha, 0.004f)
    }

    @Test
    fun `default preset at default transparency is the factory palette untouched`() {
        assertEquals(Dark, themedColors(Dark, ThemeAccent.DEFAULT, THEME_TRANSPARENCY_DEFAULT))
        assertEquals(Light, themedColors(Light, ThemeAccent.DEFAULT, THEME_TRANSPARENCY_DEFAULT))
    }

    @Test
    fun `every preset accent is readable on the page and under its on-accent text`() {
        for (preset in ThemeAccent.entries) {
            for (base in listOf(Dark, Light)) {
                val c = themedColors(base, preset, THEME_TRANSPARENCY_DEFAULT)
                assertTrue(
                    "${preset.name} dark=${base.dark} accent vs bg ${contrastRatio(c.accent, c.bg)}",
                    contrastRatio(c.accent, c.bg) >= 4.5f,
                )
                assertTrue(
                    "${preset.name} dark=${base.dark} onAccent vs accent ${contrastRatio(c.onAccent, c.accent)}",
                    contrastRatio(c.onAccent, c.accent) >= 4.5f,
                )
            }
        }
    }

    @Test
    fun `derived tokens follow the accent hue and keep factory alphas`() {
        for (base in listOf(Dark, Light)) {
            val c = themedColors(base, ThemeAccent.BLUE, THEME_TRANSPARENCY_DEFAULT)
            val a = ThemeAccent.BLUE.accent(base.dark)
            assertEquals(a, c.accent)
            assertColorEquals(a.copy(alpha = base.accentSoft.alpha), c.accentSoft, "accentSoft")
            assertColorEquals(a.copy(alpha = base.accentLine.alpha), c.accentLine, "accentLine")
            // 光晕每档 alpha 不变、色相换成蓝（蓝通道压过红通道），不留旧绿。
            val glow = c.ambientWarm + c.ambientCool
            val factory = base.ambientWarm + base.ambientCool
            glow.zip(factory).forEach { (g, f) -> assertEquals(f.alpha, g.alpha, 0.004f) }
            glow.forEach { assertTrue("glow $it should be blue-ish", it.blue > it.red) }
            // 语义色不动：警告/评分、危险、收藏、成功、金银铜。
            assertEquals(base.accentWarm, c.accentWarm)
            assertEquals(base.warmSoft, c.warmSoft)
            assertEquals(base.danger, c.danger)
            assertEquals(base.favorite, c.favorite)
            assertEquals(base.ok, c.ok)
            assertEquals(base.gold, c.gold)
            assertEquals(base.bg, c.bg)
            assertEquals(base.text, c.text)
        }
    }

    @Test
    fun `on accent picks ink for bright accents and white for dark ones`() {
        assertEquals(Color(0xFF0A0A0C), onAccentFor(Color(0xFFC8F542)))
        assertEquals(Color.White, onAccentFor(Color(0xFF0B5CAD)))
    }

    @Test
    fun `unknown stored accent falls back to default`() {
        assertEquals(ThemeAccent.DEFAULT, ThemeAccent.fromName(null))
        assertEquals(ThemeAccent.DEFAULT, ThemeAccent.fromName("NEON_FROM_THE_FUTURE"))
        assertEquals(ThemeAccent.VIOLET, ThemeAccent.fromName("VIOLET"))
    }

    @Test
    fun `transparency is clamped quantized and NaN-safe`() {
        assertEquals(0f, normalizeTransparency(-3f), 0f)
        assertEquals(1f, normalizeTransparency(7f), 0f)
        assertEquals(0.72f, normalizeTransparency(0.7234f), 0f)
        assertEquals(THEME_TRANSPARENCY_DEFAULT, normalizeTransparency(Float.NaN), 0f)
    }

    @Test
    fun `transparency alpha anchors at the factory value and respects its ends`() {
        // 72% 恰好出厂值，0/1 恰好调用方给的上下限，中间单调。
        assertEquals(0.62f, transparencyAlpha(0.62f, 0.88f, 0.42f, THEME_TRANSPARENCY_DEFAULT), 0.0001f)
        assertEquals(0.88f, transparencyAlpha(0.62f, 0.88f, 0.42f, 0f), 0.0001f)
        assertEquals(0.42f, transparencyAlpha(0.62f, 0.88f, 0.42f, 1f), 0.0001f)
        assertEquals(0.62f, transparencyAlpha(0.62f, 0.88f, 0.42f, Float.NaN), 0.0001f)
        var prev = Float.MAX_VALUE
        for (i in 0..100) {
            val a = transparencyAlpha(0.62f, 0.88f, 0.42f, i / 100f)
            assertTrue("monotonic at $i", a <= prev + 0.0001f)
            assertTrue("within ends at $i", a in 0.42f..0.88f)
            prev = a
        }
    }

    @Test
    fun `surfaces move visibly but never to fully transparent or past opaque`() {
        for (base in listOf(Dark, Light)) {
            val solid = themedColors(base, ThemeAccent.DEFAULT, 0f)
            val clear = themedColors(base, ThemeAccent.DEFAULT, 1f)
            // 导航/置顶面最透也留过半的底，字读得清；卡片/玻璃薄填充有轮廓边框垫着但也不归零。
            assertTrue(clear.bar.alpha >= 0.5f)
            assertTrue(clear.pin.alpha >= 0.55f)
            assertTrue(clear.card.alpha > 0f && clear.glass.alpha > 0f && clear.rail.alpha > 0f)
            assertTrue(solid.bar.alpha <= 1f && solid.card.alpha <= 1f)
            // 全程肉眼可见：导航面 alpha 跨度至少 0.35，卡片至少 0.1（深色薄填充）/ 0.5（浅色白卡）。
            assertTrue(solid.bar.alpha - clear.bar.alpha >= 0.35f)
            assertTrue(solid.card.alpha - clear.card.alpha >= if (base.dark) 0.1f else 0.5f)
            assertTrue(solid.glass.alpha > clear.glass.alpha)
            // 页面底、文字、弹窗面、边框不随透明度动。
            assertEquals(base.bg, clear.bg)
            assertEquals(base.text, clear.text)
            assertEquals(base.sheet, clear.sheet)
            assertEquals(base.cardBorder, clear.cardBorder)
        }
    }

    @Test
    fun `accent and transparency compose`() {
        val c = themedColors(Dark, ThemeAccent.PINK, 1f)
        assertEquals(ThemeAccent.PINK.darkAccent, c.accent)
        assertEquals(themedColors(Dark, ThemeAccent.DEFAULT, 1f).bar, c.bar)
    }

    @Test
    fun `custom hex parses the reasonable spellings and rejects the rest`() {
        assertEquals(Color(0xFFC8F542), parseThemeColor("#C8F542"))
        assertEquals(Color(0xFFC8F542), parseThemeColor(" c8f542 "))
        assertEquals(Color(0xFFFF8800), parseThemeColor("#F80"))
        assertEquals(Color(0xFFC8F542), parseThemeColor("#80C8F542")) // Android AARRGGBB，alpha 丢掉
        for (bad in listOf("", "#", "#12", "#12345", "#GGGGGG", "red", "#C8F54200FF", "0xC8F542")) {
            assertNull(bad, parseThemeColor(bad))
        }
        assertEquals("#C8F542", formatThemeColor(Color(0xFFC8F542)))
        // 存档往返：调色板浮点色量化后写成色值、再读回来是同一个色。
        val dragged = hsvToColor(ThemeHsv(213.7f, 0.63f, 0.81f))
        assertEquals(quantizeThemeColor(dragged), parseThemeColor(formatThemeColor(quantizeThemeColor(dragged))))
    }

    @Test
    fun `hsv round trips`() {
        for (h in 0..350 step 10) for (s in listOf(0f, 0.35f, 1f)) for (v in listOf(0.15f, 0.6f, 1f)) {
            val color = hsvToColor(ThemeHsv(h.toFloat(), s, v))
            val back = hsvToColor(colorToHsv(color))
            assertColorEquals(color, back, "h=$h s=$s v=$v")
        }
        assertEquals(0f, colorToHsv(Color.Black).value, 0f)
        assertEquals(1f, colorToHsv(Color.White).value, 0f)
    }

    @Test
    fun `readable custom colors take effect untouched`() {
        assertEquals(Color(0xFFC8F542), deriveCustomAccent(Color(0xFFC8F542), Dark))
        assertEquals(Color(0xFF0B5CAD), deriveCustomAccent(Color(0xFF0B5CAD), Light))
    }

    @Test
    fun `any custom color ends up readable in both modes`() {
        // 全色相 × 饱和度 × 明度扫一遍，再加纯黑/纯白/纯蓝/纯黄这些极端：
        // 生效 accent 对背景、字色对 accent 都要够 4.5:1，派生 token 跟着生效色走。
        val samples = buildList {
            for (h in 0..350 step 10) for (s in listOf(0f, 0.5f, 1f)) for (v in listOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
                add(hsvToColor(ThemeHsv(h.toFloat(), s, v)))
            }
            addAll(listOf(Color.Black, Color.White, Color.Blue, Color.Yellow, Color(0xFF777777)))
        }
        for (custom in samples) for (base in listOf(Dark, Light)) {
            val c = themedColors(base, ThemeAccent.DEFAULT, custom, THEME_TRANSPARENCY_DEFAULT)
            assertTrue("$custom dark=${base.dark} accent vs bg ${contrastRatio(c.accent, c.bg)}",
                contrastRatio(c.accent, c.bg) >= 4.499f)
            assertTrue("$custom dark=${base.dark} onAccent ${contrastRatio(c.onAccent, c.accent)}",
                contrastRatio(c.onAccent, c.accent) >= 4.499f)
            assertColorEquals(c.accent.copy(alpha = base.accentSoft.alpha), c.accentSoft, "accentSoft")
            assertColorEquals(c.accent.copy(alpha = base.accentLine.alpha), c.accentLine, "accentLine")
            assertEquals(base.danger, c.danger)
        }
    }

    @Test
    fun `custom color overrides the preset and composes with transparency`() {
        val custom = Color(0xFF5EB1FF)
        val c = themedColors(Dark, ThemeAccent.PINK, custom, 1f)
        assertEquals(deriveCustomAccent(custom, Dark), c.accent)
        assertEquals(themedColors(Dark, ThemeAccent.DEFAULT, 1f).bar, c.bar)
        // 自定义为空时完全走旧路，默认预设仍是出厂调色板。
        assertEquals(Dark, themedColors(Dark, ThemeAccent.DEFAULT, null, THEME_TRANSPARENCY_DEFAULT))
    }

    @Test
    fun `theme mode manual choice wins over system, unset follows system`() {
        // 未手动选过：跟随系统（保持升级前行为）。
        assertEquals(true, resolveDark(null, systemDark = true))
        assertEquals(false, resolveDark(null, systemDark = false))
        // 手动选过：系统怎么变都不跟。
        assertEquals(false, resolveDark(ThemeMode.LIGHT, systemDark = true))
        assertEquals(true, resolveDark(ThemeMode.DARK, systemDark = false))
        assertEquals("浅色模式", ThemeMode.LIGHT.label)
        assertEquals("深色模式", ThemeMode.DARK.label)
    }

    @Test
    fun `theme mode stored name round-trips and unknown falls back to system`() {
        assertEquals(ThemeMode.LIGHT, ThemeMode.fromNameOrNull(ThemeMode.LIGHT.name))
        assertEquals(ThemeMode.DARK, ThemeMode.fromNameOrNull(ThemeMode.DARK.name))
        assertNull(ThemeMode.fromNameOrNull(null))
        assertNull(ThemeMode.fromNameOrNull("SYSTEM"))
        assertNull(ThemeMode.fromNameOrNull("garbage"))
    }
}
