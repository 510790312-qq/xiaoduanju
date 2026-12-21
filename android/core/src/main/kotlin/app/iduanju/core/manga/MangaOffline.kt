package app.iduanju.core.manga

import org.json.JSONArray
import org.json.JSONObject

/**
 * Manga offline chapters — pure state machine + paths (U10, iOS `STV/Manga/MangaStore.swift:200-267`).
 *
 * iOS behaviour ported 1:1 where it is pure logic:
 * - key is `<item.id>#<chapterId>`; on-disk layout `Manga/<source>/<safe mangaId>/<safe chapterId>/`
 *   (`safe` keeps letters/digits/`-`/`_`, everything else becomes `_`, same as iOS `dir`).
 * - page files are `%04d.<ext>`; `idjimg://` refs always land as `.jpg`, other URLs keep their
 *   path extension only when it is jpg/jpeg/png/webp/gif, anything else (or none) becomes `.jpg`.
 * - a record starts `running`; restart turns a leftover `running` into `failed` with error "已中断";
 *   cancelling a running download drops the record entirely (iOS `CancellationError` → `offline[k] = nil`);
 *   deleting drops the record (the caller also removes the directory).
 * - `localFiles` returns the file list only when the record is `done` and non-empty.
 *
 * Everything here is pure Kotlin/JVM (no Android, no I/O): the app-side [MangaStore] owns the
 * directory, the network fetch and the coroutine job, and drives the map through these functions.
 * Persistence is a JSON array string under SharedPreferences key `stv.manga.offline`
 * (same key iOS uses in UserDefaults).
 */
enum class MangaOfflineState(val raw: String) {
    RUNNING("running"),
    DONE("done"),
    FAILED("failed");

    companion object {
        fun fromRaw(raw: String?): MangaOfflineState =
            entries.firstOrNull { it.raw == raw } ?: RUNNING
    }
}

data class MangaOfflineRecord(
    val item: MangaItem,
    val chapter: MangaChapter,
    val files: List<String> = emptyList(),
    val total: Int = 0,
    val state: MangaOfflineState = MangaOfflineState.RUNNING,
    val error: String? = null,
) {
    fun toJSON(): JSONObject = JSONObject()
        .put("item", item.json())
        .put("chapter", JSONObject().put("chapterId", chapter.chapterId).put("title", chapter.title).put("index", chapter.index))
        .put("files", JSONArray(files))
        .put("total", total)
        .put("state", state.raw)
        .put("error", error ?: JSONObject.NULL)

    companion object {
        fun fromJSON(o: JSONObject): MangaOfflineRecord? {
            val item = runCatching { MangaItem.from(o.getJSONObject("item")) }.getOrNull() ?: return null
            val c = o.optJSONObject("chapter") ?: return null
            val files = o.optJSONArray("files")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
            return MangaOfflineRecord(
                item = item,
                chapter = MangaChapter(c.optString("chapterId"), c.optString("title"), c.optInt("index")),
                files = files,
                total = o.optInt("total"),
                state = MangaOfflineState.fromRaw(o.optString("state")),
                error = o.optString("error").takeIf { it.isNotEmpty() },
            )
        }
    }
}

object MangaOffline {
    const val PREF_KEY = "stv.manga.offline"
    const val INTERRUPTED_ERROR = "已中断"

    fun key(item: MangaItem, chapter: MangaChapter): String = "${item.id}#${chapter.chapterId}"

    fun safeComponent(s: String): String =
        s.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }.joinToString("")

    /** Relative dir under the app files dir, mirroring iOS `Documents/Manga/<source>/<manga>/<chapter>`. */
    fun relativeDir(item: MangaItem, chapter: MangaChapter): String =
        "Manga/${item.source}/${safeComponent(item.mangaId)}/${safeComponent(chapter.chapterId)}"

    /** iOS `download`: `idjimg://` → jpg, else the URL path extension when it is an image type. */
    fun fileName(index: Int, url: String): String {
        val ext = if (url.startsWith(PluginMediaScheme)) {
            "jpg"
        } else {
            runCatching { java.net.URI(url).path.substringAfterLast('.', "").lowercase() }.getOrDefault("")
        }
        val kept = if (ext in setOf("jpg", "jpeg", "png", "webp", "gif")) ext else "jpg"
        return "%04d.".format(index) + kept
    }

    /** Visible page files only when fully downloaded (iOS `localPages` guard). */
    fun localFiles(record: MangaOfflineRecord?): List<String>? =
        if (record != null && record.state == MangaOfflineState.DONE && record.files.isNotEmpty()) record.files else null

    /**
     * Start a download. Returns the new map plus whether a job should actually be launched:
     * false when the chapter is already `done` or a download is `running` (iOS `download` guard:
     * `tasks[k] == nil` and `offline[k]?.state != .done`).
     */
    fun start(
        records: Map<String, MangaOfflineRecord>,
        item: MangaItem,
        chapter: MangaChapter,
    ): Pair<Map<String, MangaOfflineRecord>, Boolean> {
        val k = key(item, chapter)
        val cur = records[k]
        if (cur != null && (cur.state == MangaOfflineState.DONE || cur.state == MangaOfflineState.RUNNING)) {
            return records to false
        }
        val next = records.toMutableMap()
        next[k] = MangaOfflineRecord(item, chapter)
        return next to true
    }

    fun noteTotal(records: Map<String, MangaOfflineRecord>, key: String, total: Int): Map<String, MangaOfflineRecord> =
        update(records, key) { it.copy(total = total) }

    fun notePage(records: Map<String, MangaOfflineRecord>, key: String, fileName: String): Map<String, MangaOfflineRecord> =
        update(records, key) { it.copy(files = it.files + fileName) }

    fun complete(records: Map<String, MangaOfflineRecord>, key: String): Map<String, MangaOfflineRecord> =
        update(records, key) { it.copy(state = MangaOfflineState.DONE, error = null) }

    fun fail(records: Map<String, MangaOfflineRecord>, key: String, error: String): Map<String, MangaOfflineRecord> =
        update(records, key) { it.copy(state = MangaOfflineState.FAILED, error = error) }

    /** Cancellation drops the record entirely (iOS `catch is CancellationError { offline[k] = nil }`). */
    fun cancel(records: Map<String, MangaOfflineRecord>, key: String): Map<String, MangaOfflineRecord> =
        records - key

    fun delete(records: Map<String, MangaOfflineRecord>, key: String): Map<String, MangaOfflineRecord> =
        records - key

    /** Restart recovery (iOS `init`): a leftover `running` record becomes `failed` / "已中断". */
    fun restoreAfterRestart(records: Map<String, MangaOfflineRecord>): Map<String, MangaOfflineRecord> =
        records.mapValues { (_, r) ->
            if (r.state == MangaOfflineState.RUNNING) r.copy(state = MangaOfflineState.FAILED, error = INTERRUPTED_ERROR) else r
        }

    fun encode(records: Map<String, MangaOfflineRecord>): String =
        JSONArray(records.values.map { it.toJSON() }).toString()

    fun decode(raw: String?): Map<String, MangaOfflineRecord> {
        if (raw.isNullOrBlank()) return emptyMap()
        val out = LinkedHashMap<String, MangaOfflineRecord>()
        runCatching {
            val a = JSONArray(raw)
            for (i in 0 until a.length()) {
                val r = a.optJSONObject(i)?.let { MangaOfflineRecord.fromJSON(it) } ?: continue
                out[key(r.item, r.chapter)] = r
            }
        }
        return out
    }

    private fun update(
        records: Map<String, MangaOfflineRecord>,
        key: String,
        f: (MangaOfflineRecord) -> MangaOfflineRecord,
    ): Map<String, MangaOfflineRecord> {
        val cur = records[key] ?: return records
        val next = records.toMutableMap()
        next[key] = f(cur)
        return next
    }
}

/** Kept as a named const so [MangaOffline.fileName] does not depend on the plugin package. */
private const val PluginMediaScheme = "idjimg://"
