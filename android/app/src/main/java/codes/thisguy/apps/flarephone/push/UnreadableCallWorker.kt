package codes.thisguy.apps.flarephone.push

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import codes.thisguy.apps.flarephone.Notice
import codes.thisguy.apps.flarephone.appContainer

/**
 * After a call alert that could not be read: tells the backend the current key, then the user. One
 * job, however many of these alerts come before it has run.
 */
class UnreadableCallWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val container = applicationContext.appContainer
        if (!container.sync.run()) SyncWorker.enqueue(applicationContext)
        container.notifications.showNotice(Notice.UNREADABLE_CALL)
        return Result.success()
    }

    companion object {
        fun enqueue(context: Context) {
            val request = networkWork<UnreadableCallWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("unreadable-call", ExistingWorkPolicy.KEEP, request)
        }
    }
}
