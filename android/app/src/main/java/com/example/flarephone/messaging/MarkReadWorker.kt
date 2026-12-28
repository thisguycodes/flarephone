package com.example.flarephone.messaging

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.flarephone.appContainer
import com.example.flarephone.backend.BackendException
import com.example.flarephone.backend.isTransient
import com.example.flarephone.push.SyncWorker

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
