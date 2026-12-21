package app.iduanju.rss

data class RssFeedRecord(
    val id: String,
    val name: String,
    val url: String,
    val siteUrl: String = "",
    val icon: String = "",
    val groups: List<String> = emptyList(),
    val pluginId: String = "",
    val updatedAtMs: Long = 0L,
)

data class RssFeedTombstone(val feedId: String, val deletedAtMs: Long)

enum class RssFilter { ALL, UNREAD, STARRED, READ_LATER }

data class RssQuery(
    val feedId: String? = null,
    val group: String? = null,
    val filter: RssFilter = RssFilter.ALL,
    val query: String = "",
    val page: Int = 1,
    val pageSize: Int = 50,
)

object RssTables {
    const val FEEDS = "rss_feeds"
    const val GROUPS = "rss_groups"
    const val ARTICLES = "rss_articles"
    const val STATE = "rss_article_state"
    const val TOMBSTONES = "rss_feed_tombstones"

    val schema = listOf(
        """CREATE TABLE $FEEDS (
            id TEXT PRIMARY KEY NOT NULL,
            name TEXT NOT NULL,
            url TEXT NOT NULL,
            siteUrl TEXT NOT NULL DEFAULT '',
            icon TEXT NOT NULL DEFAULT '',
            pluginId TEXT NOT NULL DEFAULT '',
            updatedAtMs INTEGER NOT NULL DEFAULT 0
        )""",
        """CREATE TABLE $GROUPS (
            feedId TEXT NOT NULL REFERENCES $FEEDS(id) ON DELETE CASCADE,
            name TEXT NOT NULL,
            position INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY(feedId, name)
        )""",
        """CREATE TABLE $ARTICLES (
            id TEXT PRIMARY KEY NOT NULL,
            feedId TEXT NOT NULL REFERENCES $FEEDS(id) ON DELETE CASCADE,
            title TEXT NOT NULL,
            link TEXT NOT NULL,
            author TEXT NOT NULL DEFAULT '',
            publishedAtMs INTEGER NOT NULL DEFAULT 0,
            updatedAtMs INTEGER NOT NULL DEFAULT 0,
            summary TEXT NOT NULL DEFAULT '',
            content TEXT NOT NULL DEFAULT '',
            cover TEXT NOT NULL DEFAULT '',
            tags TEXT NOT NULL DEFAULT '[]'
        )""",
        """CREATE TABLE $STATE (
            id TEXT PRIMARY KEY NOT NULL REFERENCES $ARTICLES(id) ON DELETE CASCADE,
            read INTEGER NOT NULL DEFAULT 0,
            starred INTEGER NOT NULL DEFAULT 0,
            readLater INTEGER NOT NULL DEFAULT 0,
            updatedAtMs INTEGER NOT NULL DEFAULT 0
        )""",
        """CREATE TABLE $TOMBSTONES (
            feedId TEXT PRIMARY KEY NOT NULL,
            deletedAtMs INTEGER NOT NULL
        )""",
        "CREATE INDEX rss_articles_feed ON $ARTICLES(feedId)",
        "CREATE INDEX rss_articles_link ON $ARTICLES(link)",
        "CREATE INDEX rss_articles_published ON $ARTICLES(publishedAtMs DESC)",
        "CREATE INDEX rss_feeds_url ON $FEEDS(url)",
        "CREATE INDEX rss_groups_name ON $GROUPS(name)",
    )
}
