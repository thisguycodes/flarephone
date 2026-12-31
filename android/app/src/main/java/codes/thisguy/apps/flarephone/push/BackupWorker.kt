package codes.thisguy.apps.flarephone.push

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import codes.thisguy.apps.flarephone.appContainer
import codes.thisguy.apps.flarephone.data.Backup

/** Runs [Backup] while the phone charges, typically at night. Until then the backend keeps what is new. */
class BackupWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result =
        if (applicationContext.appContainer.backup.run() == Backup.Result.FAILED) Result.retry() else Result.success()

    companion object {
        /** KEEP: the waiting job covers what has changed since. */
        fun enqueue(context: Context) {
            val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).setRequiresCharging(true).build()
            val request = OneTimeWorkRequestBuilder<BackupWorker>().setConstraints(constraints).build()
            WorkManager.getInstance(context).enqueueUniqueWork("backup", ExistingWorkPolicy.KEEP, request)
        }
    }
}
