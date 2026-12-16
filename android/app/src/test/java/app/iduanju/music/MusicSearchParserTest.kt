package app.iduanju.music

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicSearchParserTest {

    @Test
    fun extractSearchTrackArraySupportsFallbackKeysAndArrays() {
        val rawArr = JSONArray("""[{"id":"1","title":"A"}]""")
        assertEquals(1, (PluginMusic.extractSearchTrackArray(rawArr) as JSONArray).length())

        for (key in listOf("items", "songs", "list", "data")) {
            val obj = JSONObject().put(key, JSONArray("""[{"id":"1","title":"Song"}]"""))
            val extracted = PluginMusic.extractSearchTrackArray(obj) as JSONArray
            assertEquals("fallback key $key should be extracted", 1, extracted.length())
        }

        val nested = JSONObject("""{"data":{"list":[{"id":"9","title":"Nested"}]}}""")
        val nestedArr = PluginMusic.extractSearchTrackArray(nested) as JSONArray
        assertEquals(1, nestedArr.length())
    }

    @Test
    fun parseSearchHasMoreRespectsExplicitFlagsAndFallbackThreshold() {
        assertTrue(PluginMusic.parseSearchHasMore(JSONObject("""{"hasMore":true}"""), 3, 50))
        assertFalse(PluginMusic.parseSearchHasMore(JSONObject("""{"hasMore":false}"""), 50, 50))
        assertFalse(PluginMusic.parseSearchHasMore(JSONObject("""{"hasMore":true}"""), 0, 50))

        assertTrue(PluginMusic.parseSearchHasMore(JSONObject("""{"isEnd":false}"""), 5, 50))
        assertFalse(PluginMusic.parseSearchHasMore(JSONObject("""{"isEnd":true}"""), 50, 50))

        // Heuristic fallback when neither hasMore nor isEnd is provided: count >= min(limit, 15)
        assertTrue(PluginMusic.parseSearchHasMore(JSONObject("""{}"""), 15, 50))
        assertFalse(PluginMusic.parseSearchHasMore(JSONObject("""{}"""), 14, 50))
        assertTrue(PluginMusic.parseSearchHasMore(JSONArray(), 10, 10))
    }
}
