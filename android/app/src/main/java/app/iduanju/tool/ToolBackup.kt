package app.iduanju.tool

import org.json.JSONArray
import org.json.JSONObject

data class ToolPortableItem(
    val key: String,
    val favorite: Boolean,
    val rank: Int,
    val updatedAtMs: Long,
) {
    fun toJson(): JSONObject = JSONObject().put("key", key).put("favorite", favorite).put("rank", rank).put("updatedAtMs", updatedAtMs)
}

class ToolBackup(private val store: ToolStore) {
    fun exportJson(): JSONObject = JSONObject().put("version", 1)
        .put("items", JSONArray(store.portableItems().map(ToolPortableItem::toJson)))

    fun importJson(value: JSONObject) {
        val items = value.optJSONArray("items") ?: return
        for (index in 0 until minOf(items.length(), 5000)) {
            val row = items.optJSONObject(index) ?: continue
            val key = row.optString("key").take(400)
            if (key.isBlank() || !key.contains(':')) continue
            store.applyPortable(ToolPortableItem(
                key, row.optBoolean("favorite"), row.optInt("rank", -1),
                row.optLong("updatedAtMs", 0L).coerceAtLeast(0L),
            ))
        }
    }
}
