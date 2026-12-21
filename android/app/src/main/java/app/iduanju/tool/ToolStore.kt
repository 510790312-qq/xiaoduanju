package app.iduanju.tool

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject

interface ToolPrefs {
    fun read(): String
    fun write(value: String)
}

private class AndroidToolPrefs(context: Context) : ToolPrefs {
    private val prefs = context.applicationContext.getSharedPreferences("tools", Context.MODE_PRIVATE)
    override fun read(): String = prefs.getString("state", "").orEmpty()
    override fun write(value: String) { prefs.edit().putString("state", value).apply() }
}

data class ToolHistoryEntry(
    val key: String,
    val summary: String,
    val createdAtMs: Long,
)

class ToolStore(private val prefs: ToolPrefs) {
    constructor(context: Context) : this(AndroidToolPrefs(context))

    var favorites by mutableStateOf<Set<String>>(emptySet())
        private set
    var recent by mutableStateOf<List<String>>(emptyList())
        private set
    var history by mutableStateOf<List<ToolHistoryEntry>>(emptyList())
        private set
    private var states = mutableMapOf<String, JSONObject>()
    private var updated = mutableMapOf<String, Long>()

    init { load() }

    fun setFavorite(key: String, enabled: Boolean) {
        favorites = if (enabled) favorites + key else favorites - key
        updated[key] = System.currentTimeMillis()
        persist()
    }

    fun recordOpen(pluginId: String, toolId: String) {
        val key = key(pluginId, toolId)
        recent = (listOf(key) + recent.filter { it != key }).take(100)
        updated[key] = System.currentTimeMillis()
        persist()
    }

    fun recordResult(pluginId: String, toolId: String, summary: String, state: Map<String, Any?>, persistKeys: Set<String>) {
        val key = key(pluginId, toolId)
        history = (listOf(ToolHistoryEntry(key, summary.take(2000), System.currentTimeMillis())) + history)
            .filter { it.key == key || it.key.startsWith("$pluginId:") }.let { own ->
                own.take(100) + history.filter { !it.key.startsWith("$pluginId:") }
            }.sortedByDescending { it.createdAtMs }.take(1000)
        val saved = JSONObject()
        state.filterKeys { it in persistKeys }.forEach { (key, value) -> saved.put(key.take(200), value) }
        states[key] = saved
        persist()
    }

    fun stateFor(pluginId: String, toolId: String): Map<String, Any?> {
        val value = states[key(pluginId, toolId)] ?: return emptyMap()
        return value.keys().asSequence().associateWith { value.opt(it) }
    }

    fun portableItems(): List<ToolPortableItem> {
        val keys = updated.keys + favorites + recent + states.keys
        return keys.distinct().map { key ->
            ToolPortableItem(key, favorites.contains(key), recent.indexOf(key), updated[key] ?: 0L)
        }.sortedBy { it.key }
    }

    fun applyPortable(item: ToolPortableItem) {
        if (item.updatedAtMs < (updated[item.key] ?: 0L)) return
        favorites = if (item.favorite) favorites + item.key else favorites - item.key
        recent = if (item.rank >= 0) {
            recent.filter { it != item.key }.toMutableList().apply { add(item.rank.coerceIn(0, size), item.key) }.take(100)
        } else recent - item.key
        updated[item.key] = item.updatedAtMs
        persist()
    }

    fun replacePortableKeys(keys: Set<String>) {
        favorites = favorites.filter { it in keys }.toSet()
        recent = recent.filter { it in keys }
        updated = updated.filterKeys { it in keys }.toMutableMap()
        persist()
    }

    fun clearHistory() {
        history = emptyList()
        persist()
    }

    fun clearRecent() {
        recent = emptyList()
        persist()
    }

    fun clearPlugin(pluginId: String) {
        favorites = favorites.filterNot { it.startsWith("$pluginId:") }.toSet()
        recent = recent.filterNot { it.startsWith("$pluginId:") }
        history = history.filterNot { it.key.startsWith("$pluginId:") }
        states.keys.filter { it.startsWith("$pluginId:") }.forEach(states::remove)
        updated.keys.filter { it.startsWith("$pluginId:") }.forEach(updated::remove)
        persist()
    }

    private fun load() {
        val root = runCatching { JSONObject(prefs.read().ifBlank { "{}" }) }.getOrElse { JSONObject() }
        favorites = strings(root.optJSONArray("favorites")).toSet()
        recent = strings(root.optJSONArray("recent")).take(100)
        val historyArray = root.optJSONArray("history") ?: JSONArray()
        history = (0 until minOf(historyArray.length(), 1000)).mapNotNull { index ->
            val row = historyArray.optJSONObject(index) ?: return@mapNotNull null
            val key = row.optString("key")
            if (key.isBlank()) null else ToolHistoryEntry(key, row.optString("summary").take(2000), row.optLong("createdAtMs"))
        }
        val stateObject = root.optJSONObject("states") ?: JSONObject()
        stateObject.keys().forEach { key -> stateObject.optJSONObject(key)?.let { states[key] = it } }
        root.optJSONObject("updated")?.let { times ->
            times.keys().forEach { key -> updated[key] = times.optLong(key, 0L).coerceAtLeast(0L) }
        }
    }

    private fun persist() {
        val stateJson = JSONObject()
        states.forEach { (key, value) -> stateJson.put(key, value) }
        val root = JSONObject()
            .put("favorites", JSONArray(favorites.sorted()))
            .put("recent", JSONArray(recent))
            .put("history", JSONArray(history.map { row -> JSONObject().put("key", row.key).put("summary", row.summary).put("createdAtMs", row.createdAtMs) }))
            .put("states", stateJson)
            .put("updated", JSONObject(updated))
        prefs.write(root.toString())
    }

    private fun key(pluginId: String, toolId: String) = "$pluginId:$toolId"
    private fun strings(array: JSONArray?): List<String> =
        (0 until minOf(array?.length() ?: 0, 1000)).map { array?.optString(it)?.take(400).orEmpty() }.filter { it.isNotEmpty() }.distinct()
}
