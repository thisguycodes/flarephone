package codes.thisguy.apps.flarephone.messaging

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import codes.thisguy.apps.flarephone.appContainer

/** Delivers one queued message; all logic lives in [DefaultMessageRepository.deliver]. */
class SendMessageWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val messageId = inputData.getString(KEY_MESSAGE_ID) ?: return Result.success()
        val repository = applicationContext.appContainer.messages as DefaultMessageRepository
        return when (repository.deliver(messageId, finalAttempt = runAttemptCount + 1 >= MAX_ATTEMPTS)) {
            SendOutcome.DONE -> Result.success()
            SendOutcome.RETRY -> Result.retry()
        }
    }

    companion object {
        const val KEY_MESSAGE_ID = "message_id"

        /** With the 10 s exponential backoff this gives up after roughly 20 minutes of failures. */
        private const val MAX_ATTEMPTS = 8
    }
}
