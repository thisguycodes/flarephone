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
import codes.thisguy.apps.flarephone.data.SessionState
import java.util.concurrent.TimeUnit

/**
 * Sends the queued messages, then reads the change feed. Whatever wants either enqueues this one job.
 *
 * The hourly run may overlap with a requested one. That is safe: [ChangeSync.sync] runs one at a time,
 * and sending a message twice under its id sends it once.
 */
class SyncWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val container = applicationContext.appContainer
        if (container.session.state.value !is SessionState.LoggedIn) return Result.success()
        val sent = container.messages.sendQueued()
        val read = try {
            container.changeSync.sync()
            true
        } catch (e: BackendException) {
            Log.w("SyncWorker", "Sync failed", e)
            !e.isTransient
        }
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
         * would be lost. Starting again is harmless: the cursor is stored, and the ids of messages are fixed.
         */
        fun enqueue(context: Context) {
            val request = networkWork<SyncWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("sync", ExistingWorkPolicy.REPLACE, request)
        }
    }
}
