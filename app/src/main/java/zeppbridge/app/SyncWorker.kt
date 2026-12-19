package zeppbridge.app

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.time.LocalDateTime
import java.util.concurrent.TimeUnit

/** Runs the sync every few hours while automatic sync is on. */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val store = Store(applicationContext)
        if (!store.autoSync) return Result.success()
        val lines = ArrayList<String>()
        val engine = SyncEngine(applicationContext) { lines += it }
        val ok = engine.sync(engine.lastDays())
        val time = LocalDateTime.now().withNano(0).toString().replace('T', ' ')
        val head = if (ok) "自動同期 $time: 完了" else "自動同期 $time: 一部失敗"
        store.lastStatus = (listOf(head) + lines).joinToString("\n").take(4000)
        return Result.success()
    }

    companion object {
        private const val NAME = "zepp_bridge_sync"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<SyncWorker>(6, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(NAME)
        }
    }
}
