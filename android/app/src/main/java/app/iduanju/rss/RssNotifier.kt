package app.iduanju.rss

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationManagerCompat
import app.iduanju.MainActivity
import app.iduanju.R
import app.iduanju.core.rss.RssArticle
import java.security.MessageDigest

class RssNotifier(private val context: Context) {
    private val app = context.applicationContext
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val prefs = app.getSharedPreferences("rss", Context.MODE_PRIVATE)

    fun notifyNew(articles: List<RssArticle>) {
        if (!NotificationManagerCompat.from(app).areNotificationsEnabled()) return
        createChannel()
        val seen = prefs.getStringSet("notified", emptySet()).orEmpty().toCollection(LinkedHashSet())
        articles.filter { !it.read }.distinctBy { it.id }.take(10).forEach { article ->
            if (!seen.add(article.id)) return@forEach
            val notificationId = stableId(article.id)
            val intent = Intent(app, MainActivity::class.java).apply {
                putExtra("route", "rss/article/" + android.net.Uri.encode(article.id))
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pending = PendingIntent.getActivity(
                app, notificationId, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(app, CHANNEL_ID) else Notification.Builder(app)
            builder.setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("RSS 新文章")
                .setContentText(article.title)
                .setSubText(article.author)
                .setAutoCancel(true)
                .setContentIntent(pending)
            manager.notify(notificationId, builder.build())
        }
        prefs.edit().putStringSet("notified", seen.toList().takeLast(5000).toSet()).apply()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "RSS 新文章", NotificationManager.IMPORTANCE_DEFAULT))
        }
    }

    private fun stableId(value: String): Int {
        val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        return (bytes[0].toInt() and 0xff shl 24) or (bytes[1].toInt() and 0xff shl 16) or
            (bytes[2].toInt() and 0xff shl 8) or (bytes[3].toInt() and 0xff)
    }

    companion object { const val CHANNEL_ID = "rss_articles" }
}
