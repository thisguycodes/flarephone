package codes.thisguy.apps.flarephone.push

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import codes.thisguy.apps.flarephone.BuildConfig
import codes.thisguy.apps.flarephone.appContainer
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.DeviceRegistration
import codes.thisguy.apps.flarephone.backend.isTransient
import codes.thisguy.apps.flarephone.data.SessionState

/** Tells the backend where to send this user's pushes. */
class RegisterDeviceWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val installationId = inputData.getString(KEY_INSTALLATION_ID) ?: return Result.failure()
        val container = applicationContext.appContainer
        if (container.session.state.value !is SessionState.LoggedIn) return Result.success()
        return try {
            container.backend.registerDevice(installationId, DeviceRegistration(appVersion = BuildConfig.VERSION_NAME))
            Result.success()
        } catch (e: BackendException) {
            Log.w("RegisterDeviceWorker", "Device registration failed", e)
            if (e.isTransient) Result.retry() else Result.failure()
        }
    }

    companion object {
        private const val KEY_INSTALLATION_ID = "installation_id"

        fun enqueue(context: Context, installationId: String) {
            val request = UserWork.request<RegisterDeviceWorker>()
                .setInputData(workDataOf(KEY_INSTALLATION_ID to installationId))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("register-device", ExistingWorkPolicy.REPLACE, request)
        }
    }
}
