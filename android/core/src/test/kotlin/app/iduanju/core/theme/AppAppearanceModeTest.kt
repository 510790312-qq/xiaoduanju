package app.iduanju.core.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppAppearanceModeTest {

    @Test fun `fromRaw parses all three modes`() {
        assertEquals(AppAppearanceMode.SYSTEM, AppAppearanceMode.fromRaw("system"))
        assertEquals(AppAppearanceMode.LIGHT, AppAppearanceMode.fromRaw("light"))
        assertEquals(AppAppearanceMode.DARK, AppAppearanceMode.fromRaw("dark"))
    }

    @Test fun `fromRaw falls back to system for unknown or missing values`() {
        assertEquals(AppAppearanceMode.SYSTEM, AppAppearanceMode.fromRaw("bogus"))
        assertEquals(AppAppearanceMode.SYSTEM, AppAppearanceMode.fromRaw(""))
        assertEquals(AppAppearanceMode.SYSTEM, AppAppearanceMode.fromRaw(null))
        // Case-sensitive: "Dark" is not a valid raw value.
        assertEquals(AppAppearanceMode.SYSTEM, AppAppearanceMode.fromRaw("Dark"))
    }

    @Test fun `system follows the system value`() {
        assertTrue(AppAppearanceMode.SYSTEM.isDark(true))
        assertFalse(AppAppearanceMode.SYSTEM.isDark(false))
    }

    @Test fun `light is never dark and dark is always dark`() {
        assertFalse(AppAppearanceMode.LIGHT.isDark(true))
        assertFalse(AppAppearanceMode.LIGHT.isDark(false))
        assertTrue(AppAppearanceMode.DARK.isDark(true))
        assertTrue(AppAppearanceMode.DARK.isDark(false))
    }

    @Test fun `key matches iOS AppThemeStore appearanceKey`() {
        assertEquals("stv.theme.appearance", AppAppearanceMode.KEY)
    }

    @Test fun `titles match iOS AppAppearanceMode titles`() {
        assertEquals("跟随系统", AppAppearanceMode.SYSTEM.title)
        assertEquals("浅色", AppAppearanceMode.LIGHT.title)
        assertEquals("深色", AppAppearanceMode.DARK.title)
    }
}
