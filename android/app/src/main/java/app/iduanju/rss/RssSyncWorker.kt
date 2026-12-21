package app.iduanju.rss

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.iduanju.IdjApp
import java.util.concurrent.TimeUnit

class RssSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val result = IdjApp.instance.rssRepository.refresh()
        if (applicationContext.getSharedPreferences("rss", Context.MODE_PRIVATE).getBoolean("notifications", false)) {
            RssNotifier(applicationContext).notifyNew(result.newArticles)
        }
        return if (result.succeeded == 0 && result.failed.isNotEmpty()) Result.retry() else Result.success()
    }

    companion object {
        private const val WORK_NAME = "rss-periodic-refresh"

        fun schedule(context: Context, enabled: Boolean, intervalHours: Int = 6) {
            val manager = WorkManager.getInstance(context)
            if (!enabled) {
                manager.cancelUniqueWork(WORK_NAME)
                return
            }
            val minutes = (intervalHours.coerceAtLeast(1) * 60L).coerceAtLeast(15L)
            val request = PeriodicWorkRequestBuilder<RssSyncWorker>(minutes, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            manager.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        }
    }
}
