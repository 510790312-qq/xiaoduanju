package app.iduanju.rss

import android.app.NotificationManager
import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import app.iduanju.core.rss.RssArticle
import org.junit.Assert.assertEquals
import org.junit.Test

class RssNotificationTest {
    @Test
    fun notifiesOnlyNewArticlesOnce() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.getSharedPreferences("rss", Context.MODE_PRIVATE).edit().remove("notified").apply()
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.cancelAll()
        val notifier = RssNotifier(context)
        val article = RssArticle(id = "new-article", title = "新文章", link = "https://example.com/new")

        notifier.notifyNew(listOf(article))
        notifier.notifyNew(listOf(article))

        assertEquals(1, manager.activeNotifications.count { it.notification.channelId == RssNotifier.CHANNEL_ID })
        notifier.notifyNew(listOf(article.copy(id = "read", read = true)))
        assertEquals(1, manager.activeNotifications.count { it.notification.channelId == RssNotifier.CHANNEL_ID })
    }
}
