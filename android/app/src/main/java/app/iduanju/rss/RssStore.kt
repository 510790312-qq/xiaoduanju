package app.iduanju.rss

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import app.iduanju.core.rss.RssArticle
import org.json.JSONArray

class RssStore(context: Context, name: String = "rss.db") :
    SQLiteOpenHelper(context.applicationContext, name, null, 2) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        RssTables.schema.forEach(db::execSQL)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) db.execSQL("ALTER TABLE ${RssTables.ARTICLES} ADD COLUMN tags TEXT NOT NULL DEFAULT '[]'")
    }

    fun upsertFeed(feed: RssFeedRecord) {
        require(feed.id.isNotBlank() && feed.name.isNotBlank() && feed.url.isNotBlank()) { "订阅 ID、名称和 URL 不能为空" }
        val db = writableDatabase
        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                put("name", feed.name.take(2000))
                put("url", feed.url)
                put("siteUrl", feed.siteUrl)
                put("icon", feed.icon)
                put("pluginId", feed.pluginId)
                put("updatedAtMs", feed.updatedAtMs.coerceAtLeast(0L))
            }
            if (db.update(RssTables.FEEDS, values, "id=?", arrayOf(feed.id)) == 0) {
                values.put("id", feed.id)
                db.insertOrThrow(RssTables.FEEDS, null, values)
            }
            db.delete(RssTables.GROUPS, "feedId=?", arrayOf(feed.id))
            feed.groups.map { it.trim().take(200) }.filter { it.isNotEmpty() }.distinct().take(50)
                .forEachIndexed { index, group ->
                    db.insertOrThrow(RssTables.GROUPS, null, ContentValues().apply {
                        put("feedId", feed.id)
                        put("name", group)
                        put("position", index)
                    })
                }
            db.delete(RssTables.TOMBSTONES, "feedId=?", arrayOf(feed.id))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun upsertArticles(feedId: String, articles: List<RssArticle>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            articles.take(5000).forEach { article ->
                require(article.feedId == feedId && article.id.isNotBlank()) { "文章与订阅不匹配或 ID 为空" }
                val values = ContentValues().apply {
                    put("feedId", feedId)
                    put("title", article.title.take(2000))
                    put("link", article.link)
                    put("author", article.author)
                    put("publishedAtMs", article.publishedAtMs.coerceAtLeast(0L))
                    put("updatedAtMs", article.updatedAtMs.coerceAtLeast(0L))
                    put("summary", article.summary)
                    put("content", article.content)
                    put("cover", article.cover)
                    put("tags", JSONArray(article.tags).toString())
                }
                if (db.update(RssTables.ARTICLES, values, "id=?", arrayOf(article.id)) == 0) {
                    values.put("id", article.id)
                    db.insertOrThrow(RssTables.ARTICLES, null, values)
                }
                if (article.read || article.starred || article.readLater) {
                    db.insertWithOnConflict(
                        RssTables.STATE,
                        null,
                        stateValues(article.id, article.read, article.starred, article.readLater, article.stateUpdatedAtMs),
                        SQLiteDatabase.CONFLICT_IGNORE,
                    )
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun articles(query: RssQuery = RssQuery()): List<RssArticle> {
        val where = StringBuilder("1=1")
        val args = ArrayList<String>()
        query.feedId?.trim()?.takeIf { it.isNotEmpty() }?.let {
            where.append(" AND a.feedId=?")
            args += it
        }
        query.group?.trim()?.takeIf { it.isNotEmpty() }?.let {
            where.append(" AND EXISTS (SELECT 1 FROM ${RssTables.GROUPS} g WHERE g.feedId=a.feedId AND g.name=?)")
            args += it
        }
        when (query.filter) {
            RssFilter.ALL -> Unit
            RssFilter.UNREAD -> where.append(" AND COALESCE(s.read,0)=0")
            RssFilter.STARRED -> where.append(" AND COALESCE(s.starred,0)=1")
            RssFilter.READ_LATER -> where.append(" AND COALESCE(s.readLater,0)=1")
        }
        query.query.trim().takeIf { it.isNotEmpty() }?.let {
            val pattern = "%${it.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")}%"
            where.append(" AND (a.title LIKE ? ESCAPE '\\' OR a.summary LIKE ? ESCAPE '\\' OR a.author LIKE ? ESCAPE '\\' OR a.tags LIKE ? ESCAPE '\\')")
            args += listOf(pattern, pattern, pattern, pattern)
        }
        val size = query.pageSize.coerceIn(1, 500)
        val offset = (query.page.coerceAtLeast(1) - 1).toLong() * size
        val sql = """SELECT a.*, COALESCE(s.read,0) AS read, COALESCE(s.starred,0) AS starred,
            COALESCE(s.readLater,0) AS readLater, COALESCE(s.updatedAtMs,0) AS stateUpdatedAtMs
            FROM ${RssTables.ARTICLES} a LEFT JOIN ${RssTables.STATE} s ON s.id=a.id
            WHERE $where ORDER BY a.publishedAtMs DESC, a.id DESC LIMIT $size OFFSET $offset"""
        return readableDatabase.rawQuery(sql, args.toTypedArray()).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.article())
            }
        }
    }

    fun article(id: String): RssArticle? = readableDatabase.rawQuery(
        """SELECT a.*, COALESCE(s.read,0) AS read, COALESCE(s.starred,0) AS starred,
            COALESCE(s.readLater,0) AS readLater, COALESCE(s.updatedAtMs,0) AS stateUpdatedAtMs FROM ${RssTables.ARTICLES} a
            LEFT JOIN ${RssTables.STATE} s ON s.id=a.id WHERE a.id=? LIMIT 1""",
        arrayOf(id),
    ).use { if (it.moveToFirst()) it.article() else null }

    fun feeds(): List<RssFeedRecord> {
        val groups = readableDatabase.rawQuery(
            "SELECT feedId,name FROM ${RssTables.GROUPS} ORDER BY feedId,position", null,
        ).use { cursor ->
            val result = LinkedHashMap<String, MutableList<String>>()
            while (cursor.moveToNext()) result.getOrPut(cursor.getString(0)) { ArrayList() }.add(cursor.getString(1))
            result
        }
        return readableDatabase.rawQuery(
            "SELECT * FROM ${RssTables.FEEDS} ORDER BY name COLLATE NOCASE,id", null,
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val id = cursor.getString("id")
                    add(RssFeedRecord(
                        id = id,
                        name = cursor.getString("name"),
                        url = cursor.getString("url"),
                        siteUrl = cursor.getString("siteUrl"),
                        icon = cursor.getString("icon"),
                        groups = groups[id].orEmpty(),
                        pluginId = cursor.getString("pluginId"),
                        updatedAtMs = cursor.getLong("updatedAtMs"),
                    ))
                }
            }
        }
    }

    fun hasFeed(feedId: String): Boolean = readableDatabase.rawQuery(
        "SELECT 1 FROM ${RssTables.FEEDS} WHERE id=? LIMIT 1", arrayOf(feedId),
    ).use { it.moveToFirst() }

    fun markRead(ids: List<String>, read: Boolean) {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            ids.distinct().take(5000).forEach { id ->
                val exists = db.rawQuery("SELECT 1 FROM ${RssTables.ARTICLES} WHERE id=?", arrayOf(id)).use { it.moveToFirst() }
                if (exists) {
                    db.insertWithOnConflict(RssTables.STATE, null, ContentValues().apply { put("id", id) }, SQLiteDatabase.CONFLICT_IGNORE)
                    db.update(RssTables.STATE, ContentValues().apply {
                        put("read", if (read) 1 else 0)
                        put("updatedAtMs", now)
                    }, "id=?", arrayOf(id))
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun setRead(id: String, read: Boolean) = updateState(id, "read", read)
    fun setStarred(id: String, starred: Boolean) = updateState(id, "starred", starred)
    fun setReadLater(id: String, readLater: Boolean) = updateState(id, "readLater", readLater)

    fun removeFeed(feedId: String, deletedAtMs: Long = System.currentTimeMillis()) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.insertWithOnConflict(RssTables.TOMBSTONES, null, ContentValues().apply {
                put("feedId", feedId)
                put("deletedAtMs", deletedAtMs.coerceAtLeast(0L))
            }, SQLiteDatabase.CONFLICT_REPLACE)
            db.delete(RssTables.FEEDS, "id=?", arrayOf(feedId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun deletedFeedAt(feedId: String): Long = readableDatabase.rawQuery(
        "SELECT deletedAtMs FROM ${RssTables.TOMBSTONES} WHERE feedId=?", arrayOf(feedId),
    ).use { if (it.moveToFirst()) it.getLong(0) else 0L }

    fun tombstones(): List<RssFeedTombstone> = readableDatabase.rawQuery(
        "SELECT feedId,deletedAtMs FROM ${RssTables.TOMBSTONES}", null,
    ).use { cursor ->
        buildList { while (cursor.moveToNext()) add(RssFeedTombstone(cursor.getString(0), cursor.getLong(1))) }
    }

    private fun updateState(id: String, column: String, value: Boolean) {
        require(column in setOf("read", "starred", "readLater"))
        val db = writableDatabase
        db.beginTransaction()
        try {
            val exists = db.rawQuery("SELECT 1 FROM ${RssTables.ARTICLES} WHERE id=?", arrayOf(id)).use { it.moveToFirst() }
            if (!exists) throw IllegalArgumentException("文章不存在")
            db.insertWithOnConflict(RssTables.STATE, null, ContentValues().apply { put("id", id) }, SQLiteDatabase.CONFLICT_IGNORE)
            db.update(RssTables.STATE, ContentValues().apply {
                put(column, if (value) 1 else 0)
                put("updatedAtMs", System.currentTimeMillis())
            }, "id=?", arrayOf(id))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun stateValues(id: String, read: Boolean, starred: Boolean, readLater: Boolean, updatedAtMs: Long) =
        ContentValues().apply {
            put("id", id)
            put("read", if (read) 1 else 0)
            put("starred", if (starred) 1 else 0)
            put("readLater", if (readLater) 1 else 0)
            put("updatedAtMs", updatedAtMs)
        }

    private fun Cursor.article(): RssArticle = RssArticle(
        id = getString("id"),
        feedId = getString("feedId"),
        title = getString("title"),
        link = getString("link"),
        author = getString("author"),
        publishedAtMs = getLong("publishedAtMs"),
        updatedAtMs = getLong("updatedAtMs"),
        summary = getString("summary"),
        content = getString("content"),
        cover = getString("cover"),
        tags = runCatching {
            val array = JSONArray(getString("tags"))
            (0 until minOf(array.length(), 30)).mapNotNull {
                array.optString(it).trim().take(200).takeIf(String::isNotEmpty)
            }.distinct()
        }.getOrDefault(emptyList()),
        read = getInt("read") != 0,
        starred = getInt("starred") != 0,
        readLater = getInt("readLater") != 0,
        stateUpdatedAtMs = getLong("stateUpdatedAtMs"),
    )

    private fun Cursor.getString(name: String): String = getString(getColumnIndexOrThrow(name)).orEmpty()
    private fun Cursor.getLong(name: String): Long = getLong(getColumnIndexOrThrow(name))
    private fun Cursor.getInt(name: String): Int = getInt(getColumnIndexOrThrow(name))
}
