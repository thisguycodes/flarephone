package codes.thisguy.apps.flarephone.push

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import codes.thisguy.apps.flarephone.appContainer
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.isTransient
import codes.thisguy.apps.flarephone.data.ChangeSync
import codes.thisguy.apps.flarephone.data.MessageRepository
import codes.thisguy.apps.flarephone.data.SessionState
import java.util.concurrent.TimeUnit

/**
 * Reads the change feed, then sends the queued messages. Whatever wants either enqueues this one job.
 * The feed comes first, so that news does not wait for an upload.
 *
 * The hourly run may overlap with a requested one. That is safe: [ChangeSync.sync] and
 * [MessageRepository.sendQueued] each run one at a time.
 */
class SyncWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val container = applicationContext.appContainer
        if (container.session.state.value !is SessionState.LoggedIn) return Result.success()
        val read = try {
            container.changeSync.sync()
            true
        } catch (e: BackendException) {
            Log.w("SyncWorker", "Sync failed", e)
            !e.isTransient
        }
        val sent = container.messages.sendQueued()
        return if (sent && read) Result.success() else Result.retry()
    }

    companion object {
        /** Pushes normally request the job. This is how long a lost one can go unnoticed. */
        private const val RECONCILE_MINUTES = 60L

        /**
         * Restarts the hour until the job next runs by itself. Every completed read of the feed calls
         * this, also the hourly run: UPDATE leaves a running job alone and applies to its next run.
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
         * would be lost. Starting again is harmless: the cursor is stored, and a message that is being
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
