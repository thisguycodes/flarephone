package codes.thisguy.apps.flarephone.messaging

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.workDataOf
import codes.thisguy.apps.flarephone.push.UserWork

/** Schedules what a conversation has to tell the backend. */
interface SendScheduler {
    /** Delivers a queued outbound message. */
    fun enqueue(messageId: String, conversationId: String)

    /** Reports the conversation as read up to this message. */
    fun enqueueRead(messageId: String, conversationId: String)
}

class WorkManagerSendScheduler(context: Context) : SendScheduler {
    private val context = context.applicationContext

    /** One chain per conversation: its messages go out one after the other, in the order they were written. */
    override fun enqueue(messageId: String, conversationId: String) {
        val request = UserWork.request<SendMessageWorker>()
            .setInputData(workDataOf(SendMessageWorker.KEY_MESSAGE_ID to messageId))
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork("send-$conversationId", ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    /** Only the newest position counts. */
    override fun enqueueRead(messageId: String, conversationId: String) {
        val request = UserWork.request<MarkReadWorker>()
            .setInputData(workDataOf(MarkReadWorker.KEY_MESSAGE_ID to messageId))
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork("read-$conversationId", ExistingWorkPolicy.REPLACE, request)
    }
}
