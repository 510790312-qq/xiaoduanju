package app.iduanju.core.rss

data class RssFeed(
    val title: String,
    val siteUrl: String,
    val icon: String = "",
    val articles: List<RssArticle>,
)

data class RssArticle(
    val id: String,
    val feedId: String = "",
    val title: String,
    val link: String,
    val author: String = "",
    val publishedAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val summary: String = "",
    val content: String = "",
    val cover: String = "",
    val read: Boolean = false,
    val starred: Boolean = false,
    val readLater: Boolean = false,
    val stateUpdatedAtMs: Long = 0L,
    val tags: List<String> = emptyList(),
)
