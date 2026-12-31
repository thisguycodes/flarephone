package codes.thisguy.apps.flarephone.push

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import codes.thisguy.apps.flarephone.appContainer
import codes.thisguy.apps.flarephone.data.Restore

/** Runs [Restore]: what a new phone needs, and a backup that does not wait for the charger. */
class RestoreWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result =
        if (applicationContext.appContainer.restore.run()) Result.success() else Result.retry()

    companion object {
        /** [policy] is REPLACE if the user asks for it: then it must not wait for its next try. */
        fun enqueue(context: Context, policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP) {
            val request = networkWork<RestoreWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("restore", policy, request)
        }
    }
}
