package com.example.flarephone.push

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.flarephone.appContainer
import com.example.flarephone.backend.BackendException
import com.example.flarephone.backend.isTransient

/** Reads the change feed. Everything that makes the app look for changes enqueues this one job. */
class SyncWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = try {
        applicationContext.appContainer.changeSync.sync()
        Result.success()
    } catch (e: BackendException) {
        Log.w("SyncWorker", "Sync failed", e)
        if (e.isTransient) Result.retry() else Result.success()
    }

    companion object {
        /**
         * REPLACE: with KEEP a push that arrives while the job has already read the last page
         * would be lost. The stored cursor makes starting again harmless.
         */
        fun enqueue(context: Context) {
            val request = UserWork.request<SyncWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("sync", ExistingWorkPolicy.REPLACE, request)
        }
    }
}
