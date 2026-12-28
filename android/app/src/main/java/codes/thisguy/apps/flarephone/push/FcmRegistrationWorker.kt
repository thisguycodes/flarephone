package codes.thisguy.apps.flarephone.push

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import codes.thisguy.apps.flarephone.appContainer
import codes.thisguy.apps.flarephone.data.SessionState

/** Registers with FCM, which does not try again by itself. [RegisterDeviceWorker] then tells the backend. */
class FcmRegistrationWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = when {
        applicationContext.appContainer.session.state.value !is SessionState.LoggedIn -> Result.success()
        PushRegistrar.register(applicationContext) -> Result.success()
        else -> Result.retry()
    }

    companion object {
        fun enqueue(context: Context) {
            val request = UserWork.request<FcmRegistrationWorker>().build()
            WorkManager.getInstance(context).enqueueUniqueWork("register-fcm", ExistingWorkPolicy.REPLACE, request)
        }
    }
}
