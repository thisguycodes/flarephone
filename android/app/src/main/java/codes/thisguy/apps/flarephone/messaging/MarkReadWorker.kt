package codes.thisguy.apps.flarephone.messaging

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import codes.thisguy.apps.flarephone.appContainer
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.isTransient
import codes.thisguy.apps.flarephone.push.SyncWorker

/** Tells the backend how far a conversation has been read. */
class MarkReadWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val messageId = inputData.getString(KEY_MESSAGE_ID) ?: return Result.failure()
        return try {
            applicationContext.appContainer.backend.markRead(messageId)
            // A sync that ran before this has brought the old unread count back.
            SyncWorker.enqueue(applicationContext)
            Result.success()
        } catch (e: BackendException) {
            Log.w("MarkReadWorker", "markRead failed", e)
            if (e.isTransient) Result.retry() else Result.failure()
        }
    }

    companion object {
        const val KEY_MESSAGE_ID = "message_id"
    }
}
