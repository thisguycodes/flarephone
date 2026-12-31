package codes.thisguy.apps.flarephone.push

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import codes.thisguy.apps.flarephone.appContainer
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.isTransient
import codes.thisguy.apps.flarephone.data.SessionState

/** Sends the queued messages, then reads the change feed. Whatever wants either enqueues this one job. */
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
