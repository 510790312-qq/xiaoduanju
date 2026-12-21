package app.iduanju.data

import app.iduanju.core.sync.CanonicalJson
import app.iduanju.core.sync.SyncBaseline
import app.iduanju.core.sync.ThreeWayMerger
import app.iduanju.core.util.Base64Codec
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BottomTabPrefsAndSyncTest {
    private val merger = ThreeWayMerger()

    @Test
    fun orderedKeysRespectsVisibilityAndSavedOrder() {
        assertEquals(
            listOf("home", "discover", "music", "novel", "profile"),
            BottomTabPrefs.orderedKeys(emptyList(), showMusic = true, showNovel = true),
        )
        assertEquals(
            listOf("home", "discover", "profile"),
            BottomTabPrefs.orderedKeys(emptyList(), showMusic = false, showNovel = false),
        )
        val saved = listOf("discover", "comic", "profile", "music", "telegram", "home")
        assertEquals(
            listOf("discover", "profile", "music", "home"),
            BottomTabPrefs.orderedKeys(saved, showMusic = true, showNovel = false),
        )
        assertEquals(
            listOf("discover", "profile", "home", "novel"),
            BottomTabPrefs.orderedKeys(saved, showMusic = false, showNovel = true),
        )
    }

    @Test
    fun mergeOrderPreservesForeignDesktopAndHiddenKeys() {
        val existing = listOf("home", "comic", "discover", "telegram", "music", "profile")
        val reordered = listOf("discover", "home", "profile")
        val merged = BottomTabPrefs.mergeOrderPreservingForeign(existing, reordered)
        assertEquals(listOf("discover", "home", "profile", "comic", "telegram", "music"), merged)
    }

    @Test
    fun customLabelsTrimCapResetAndPreserveForeignKeys() {
        var labels = BottomTabPrefs.sanitizeLabels(
            mapOf("comic" to "国漫", "telegram" to "频道", "discover" to "  看剧  "),
        )
        assertEquals("看剧", BottomTabPrefs.displayLabel(labels, "discover"))
        assertEquals("首页", BottomTabPrefs.displayLabel(labels, "home"))

        // Max 12 chars cap
        labels = BottomTabPrefs.updateLabel(labels, "home", "1234567890123456")
        assertEquals("123456789012", labels["home"])

        // Setting equal to default removes entry while keeping foreign keys
        labels = BottomTabPrefs.updateLabel(labels, "home", "首页")
        assertFalse(labels.containsKey("home"))
        assertEquals("国漫", labels["comic"])
        assertEquals("频道", labels["telegram"])

        // Blank clears custom label
        labels = BottomTabPrefs.updateLabel(labels, "discover", "   ")
        assertFalse(labels.containsKey("discover"))
        assertEquals("找剧", BottomTabPrefs.displayLabel(labels, "discover"))
    }

    @Test
    fun tvRailProjectionKeepsSupportedOrder() {
        assertEquals(
            listOf("discover", "profile", "home"),
            BottomTabPrefs.orderedTvTabKeys(listOf("music", "discover", "comic", "profile", "novel", "home")),
        )
    }

    @Test
    fun syncPrefKeysOwnershipAndDeviceLocalExclusion() {
        assertTrue(SyncPrefKeys.isPortableOwned(SyncPrefKeys.PREFS_IDJ, SettingsStore.KEY_BOTTOM_TAB_ORDER))
        assertTrue(SyncPrefKeys.isPortableOwned(SyncPrefKeys.PREFS_IDJ, SettingsStore.KEY_BOTTOM_TAB_LABELS))
        assertTrue(SyncPrefKeys.isPortableOwned(SyncPrefKeys.PREFS_IDJ, "stv.home.showRss"))
        assertTrue(SyncPrefKeys.isPortableOwned(SyncPrefKeys.PREFS_IDJ, "stv.home.showTools"))
        assertFalse(SyncPrefKeys.isThreeWayScalar(SyncPrefKeys.PREFS_IDJ, SettingsStore.KEY_BOTTOM_TAB_ORDER))
        assertFalse(SyncPrefKeys.isThreeWayScalar(SyncPrefKeys.PREFS_IDJ, SettingsStore.KEY_BOTTOM_TAB_LABELS))

        assertTrue(SyncPrefKeys.isDeviceLocal(SyncPrefKeys.PREFS_IDJ, SettingsStore.KEY_LAST_AUTO_REFRESH_SUBS_AT))
        assertFalse(SyncPrefKeys.isThreeWayScalar(SyncPrefKeys.PREFS_IDJ, SettingsStore.KEY_LAST_AUTO_REFRESH_SUBS_AT))

        assertFalse(SyncPrefKeys.isDeviceLocal(SyncPrefKeys.PREFS_IDJ, SettingsStore.KEY_AUTO_REFRESH_SUBS))
        assertTrue(SyncPrefKeys.isThreeWayScalar(SyncPrefKeys.PREFS_IDJ, SettingsStore.KEY_AUTO_REFRESH_SUBS))
    }

    @Test
    fun syncV2RoundtripPropagatesResetAndPreservesDesktopKeys() {
        val baseHomePrefs = JSONObject()
            .put("bottomTabOrder", JSONArray(listOf("discover", "comic", "home", "telegram", "profile")))
            .put("bottomTabLabels", JSONObject().put("discover", "影库").put("comic", "国漫"))
        val baseArchive = archive(baseHomePrefs)
        val base = SyncBaseline.hash(ConfigDocExtractor.extract(baseArchive))

        // Local device clicks "恢复默认" -> exports empty [] and {} (must NOT be omitted!).
        val localReset = archive(
            JSONObject()
                .put("bottomTabOrder", JSONArray())
                .put("bottomTabLabels", JSONObject()),
        )
        val remoteStale = archive(JSONObject(baseHomePrefs.toString()))
        val mergedReset = merger.merge(
            ConfigDocExtractor.extract(localReset),
            base,
            ConfigDocExtractor.extract(remoteStale),
            NOW,
        )
        ConfigDocWriter.apply(remoteStale, mergedReset)
        val hpAfterReset = remoteStale.getJSONObject("portable").getJSONObject("homePrefs")
        assertEquals(0, hpAfterReset.getJSONArray("bottomTabOrder").length())
        assertEquals(0, hpAfterReset.getJSONObject("bottomTabLabels").length())

        // Remote desktop adds foreign keys while local is untouched -> Android adopts and preserves them.
        val remoteDesktop = archive(
            JSONObject()
                .put("bottomTabOrder", JSONArray(listOf("home", "comic", "discover", "telegram", "profile")))
                .put("bottomTabLabels", JSONObject().put("comic", "漫屋").put("discover", "片库")),
        )
        val mergedFromDesktop = merger.merge(
            ConfigDocExtractor.extract(baseArchive),
            base,
            ConfigDocExtractor.extract(remoteDesktop),
            NOW + 1,
        )
        ConfigDocWriter.apply(remoteDesktop, mergedFromDesktop)
        val hpDesktop = remoteDesktop.getJSONObject("portable").getJSONObject("homePrefs")
        val orderArr = hpDesktop.getJSONArray("bottomTabOrder")
        assertEquals(
            listOf("home", "comic", "discover", "telegram", "profile"),
            (0 until orderArr.length()).map { orderArr.getString(it) },
        )
        assertEquals("漫屋", hpDesktop.getJSONObject("bottomTabLabels").getString("comic"))
        assertEquals("片库", hpDesktop.getJSONObject("bottomTabLabels").getString("discover"))

        // Native lastAutoRefreshSubsAt must never appear in synced android:idj group.
        val nativeAfter = JSONObject(String(Base64Codec.decode(remoteDesktop.getString("androidPrefsBase64"))))
        assertFalse(nativeAfter.optJSONObject("idj")?.has(SettingsStore.KEY_LAST_AUTO_REFRESH_SUBS_AT) == true)
    }

    private fun archive(homePrefs: JSONObject): JSONObject {
        val native = JSONObject().put(
            "idj",
            JSONObject()
                .put(SettingsStore.KEY_BOTTOM_TAB_ORDER, JSONObject().put("t", "s").put("v", "[]"))
                .put(SettingsStore.KEY_BOTTOM_TAB_LABELS, JSONObject().put("t", "s").put("v", "{}"))
                .put(SettingsStore.KEY_LAST_AUTO_REFRESH_SUBS_AT, JSONObject().put("t", "l").put("v", 123456789L))
                .put(SettingsStore.KEY_AUTO_REFRESH_SUBS, JSONObject().put("t", "b").put("v", true)),
        )
        return JSONObject()
            .put("magic", AppBackup.MAGIC_STRING)
            .put("portable", JSONObject().put("homePrefs", homePrefs))
            .put("androidPrefsBase64", Base64Codec.encode(native.toString().toByteArray()))
    }

    private companion object {
        const val NOW = 1_800_000_000_000L
        init {
            CanonicalJson.of(JSONObject().put("probe", 1))
        }
    }
}
