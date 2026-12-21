package app.iduanju.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import app.iduanju.IdjApp
import app.iduanju.core.rss.RssArticle
import app.iduanju.core.rss.RssIds
import app.iduanju.rss.RssFeedRecord
import org.json.JSONObject

class QaReferenceFixtureReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        Thread {
            runCatching {
                val app = IdjApp.instance
                if (intent.getBooleanExtra("toolPrivacy", false)) {
                    val bundle = JSONObject().put("manifest", JSONObject(context.assets.open("tool-privacy-query/manifest.json").bufferedReader().readText()))
                        .put("files", JSONObject().put("main.js", context.assets.open("tool-privacy-query/main.js").bufferedReader().readText()))
                    app.plugins.install(bundle.toString(), "qa")
                    Log.i("IDJ-QA", "privacy query tool installed")
                    return@runCatching
                }
                if (intent.getBooleanExtra("rssIfanr", false)) {
                    val bundle = JSONObject().put("manifest", JSONObject(context.assets.open("rss-ifanr/manifest.json").bufferedReader().readText()))
                        .put("files", JSONObject().put("main.js", context.assets.open("rss-ifanr/main.js").bufferedReader().readText()))
                    app.plugins.install(bundle.toString(), "qa")
                    kotlinx.coroutines.runBlocking {
                        app.rssRepository.addPlugin("com.ifanr.rss")
                        app.rssRepository.refresh()
                    }
                    Log.i("IDJ-QA", "ifanr plugin installed and refreshed")
                    return@runCatching
                }
                val bundle = JSONObject().put("manifest", JSONObject(context.assets.open("tool-local-text/manifest.json").bufferedReader().readText()))
                    .put("files", JSONObject().put("main.js", context.assets.open("tool-local-text/main.js").bufferedReader().readText()))
                app.plugins.install(bundle.toString(), "qa")
                val url = "https://example.com/feed.xml"
                val feedId = RssIds.feed(url)
                app.rssStore.upsertFeed(RssFeedRecord(feedId, "界面验收频道", url, groups = listOf("示例"), updatedAtMs = System.currentTimeMillis()))
                app.rssStore.upsertArticles(feedId, listOf(RssArticle(
                    id = RssIds.localArticle(feedId, "welcome"), feedId = feedId,
                    title = "欢迎使用 i短剧 RSS 阅读", link = "https://example.com/articles/welcome",
                    author = "i短剧", publishedAtMs = 1700000000000L, summary = "本地合成数据，用于检查文章流与阅读器。",
                    content = "<article><p>这是 MuMu 界面验收使用的本地正文。</p><p>不依赖网络或第三方内容。</p></article>",
                )))
            }.onSuccess { Log.i("IDJ-QA", "reference fixtures seeded") }
                .onFailure { Log.w("IDJ-QA", "reference fixtures failed", it) }
            pending.finish()
        }.start()
    }
}
