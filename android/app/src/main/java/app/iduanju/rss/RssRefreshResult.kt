package app.iduanju.rss

import app.iduanju.core.rss.RssArticle

data class RssRefreshError(val feedId: String, val message: String)

data class RssRefreshResult(
    val succeeded: Int = 0,
    val failed: List<RssRefreshError> = emptyList(),
    val newArticles: List<RssArticle> = emptyList(),
)
