package codes.thisguy.apps.flarephone.push

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import codes.thisguy.apps.flarephone.appContainer
import codes.thisguy.apps.flarephone.data.Sync
import java.util.concurrent.TimeUnit

/** Runs [Sync]. Whatever wants something from it enqueues this one job. The hourly run may overlap with it. */
class SyncWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result =
        if (applicationContext.appContainer.sync.run()) Result.success() else Result.retry()

    companion object {
        /** News normally comes by push. This is how long a lost one can go unnoticed. */
        private const val RECONCILE_MINUTES = 60L

        /**
         * Restarts the hour until the job next runs by itself. Every completed read of the queue and
         * every push without a gap calls this, also the hourly run: UPDATE leaves a running job alone and
         * applies to its next run.
         */
        fun scheduleNext(context: Context) {
            val next = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(RECONCILE_MINUTES)
            val request = PeriodicWorkRequestBuilder<SyncWorker>(RECONCILE_MINUTES, TimeUnit.MINUTES)
                .setConstraints(NEEDS_NETWORK)
                .setNextScheduleTimeOverride(next)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork("hourly-sync", ExistingPeriodicWorkPolicy.UPDATE, request)
        }

        /**
         * REPLACE: with KEEP a push that arrives while the job has already read the last page
         * would be lost. Starting again is harmless: what was read is stored, and a message that is being
         * sent is not interrupted.
         */
        fun enqueue(context: Context) {
            val request = networkWork<SyncWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("sync", ExistingWorkPolicy.REPLACE, request)
        }
    }
}
