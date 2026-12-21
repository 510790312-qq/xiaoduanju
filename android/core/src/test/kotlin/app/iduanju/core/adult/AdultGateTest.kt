package app.iduanju.core.adult

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdultGateTest {

    @Test fun `master off hides everything even when sub switches are on`() {
        val s = AdultGateState(master = false, channels = true, manga = true, huangguo = true)
        assertFalse(s.showAdultChannels)
        assertFalse(s.showAdultManga)
        assertFalse(s.showHuangguo)
    }

    @Test fun `each sub switch gates only its own content`() {
        val s = AdultGateState(master = true, channels = true, manga = false, huangguo = false)
        assertTrue(s.showAdultChannels)
        assertFalse(s.showAdultManga)
        assertFalse(s.showHuangguo)
        val s2 = AdultGateState(master = true, channels = false, manga = true, huangguo = true)
        assertFalse(s2.showAdultChannels)
        assertTrue(s2.showAdultManga)
        assertTrue(s2.showHuangguo)
    }

    @Test fun `legacy migration copies master to all three subs`() {
        assertEquals(AdultGateState(true, true, true, true), AdultGateState.migrateFromLegacy(true))
        assertEquals(AdultGateState(false, false, false, false), AdultGateState.migrateFromLegacy(false))
    }

    @Test fun `legacy android backup only adultUnlocked restores as master for everything`() {
        // 旧版 Android 备份：adultUnlocked 就是总开关。
        val on = AdultGateState.fromBackup(null, null, null, true)
        assertEquals(AdultGateState(true, true, true, true), on)
        val off = AdultGateState.fromBackup(null, null, null, false)
        assertEquals(AdultGateState(false, false, false, false), off)
    }

    @Test fun `ios backup maps adultUnlocked to huangguo only`() {
        // iOS 备份：adultUnlocked = 黄果；homePrefs 里有 adultChannels/adultManga。
        val s = AdultGateState.fromBackup(
            homePrefsAdultChannels = true,
            homePrefsAdultManga = false,
            homePrefsAdultMaster = null,
            adultUnlocked = true,
        )
        assertTrue(s.master) // 任一分开关开则总开关开
        assertTrue(s.showAdultChannels)
        assertFalse(s.showAdultManga)
        assertTrue(s.showHuangguo)
    }

    @Test fun `ios backup with everything off derives master off`() {
        val s = AdultGateState.fromBackup(
            homePrefsAdultChannels = false,
            homePrefsAdultManga = false,
            homePrefsAdultMaster = null,
            adultUnlocked = false,
        )
        assertEquals(AdultGateState(false, false, false, false), s)
    }

    @Test fun `ios backup huangguo on alone does not open channels or manga`() {
        val s = AdultGateState.fromBackup(
            homePrefsAdultChannels = false,
            homePrefsAdultManga = false,
            homePrefsAdultMaster = null,
            adultUnlocked = true,
        )
        assertTrue(s.master)
        assertFalse(s.showAdultChannels)
        assertFalse(s.showAdultManga)
        assertTrue(s.showHuangguo)
    }

    @Test fun `new android backup round trip preserves all four switches`() {
        val orig = AdultGateState(master = true, channels = false, manga = true, huangguo = false)
        val enc = orig.encodeForExport()
        // adultUnlocked 恒等于黄果，不是总开关。
        assertFalse(enc.adultUnlocked)
        assertTrue(enc.adultMaster)
        val back = AdultGateState.fromBackup(enc.adultChannels, enc.adultManga, enc.adultMaster, enc.adultUnlocked)
        assertEquals(orig, back)
    }

    @Test fun `export of master on with all subs off round trips`() {
        val orig = AdultGateState(master = true, channels = false, manga = false, huangguo = false)
        val enc = orig.encodeForExport()
        val back = AdultGateState.fromBackup(enc.adultChannels, enc.adultManga, enc.adultMaster, enc.adultUnlocked)
        assertEquals(orig, back)
    }

    @Test fun `partial homePrefs missing sub defaults to off`() {
        // 只有 channels 键的备份：manga 缺失按关处理。
        val s = AdultGateState.fromBackup(
            homePrefsAdultChannels = true,
            homePrefsAdultManga = null,
            homePrefsAdultMaster = true,
            adultUnlocked = false,
        )
        assertTrue(s.showAdultChannels)
        assertFalse(s.showAdultManga)
        assertFalse(s.showHuangguo)
    }
}
