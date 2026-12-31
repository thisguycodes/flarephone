package codes.thisguy.apps.flarephone.push

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import codes.thisguy.apps.flarephone.appContainer
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.isTransient
import codes.thisguy.apps.flarephone.data.SessionState
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.installations.FirebaseInstallations
import com.google.firebase.messaging.FirebaseMessaging
import java.util.concurrent.ExecutionException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/**
 * Turns on FCM delivery and tells the backend where to send this user's pushes. FCM does not try
 * again by itself. Without Firebase (no google-services.json) it does nothing.
 */
class RegisterDeviceWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val container = applicationContext.appContainer
        if (container.session.state.value !is SessionState.LoggedIn) return Result.success()
        if (FirebaseApp.getApps(applicationContext).isEmpty()) return Result.success()
        return try {
            val installationId = runInterruptible(Dispatchers.IO) {
                Tasks.await(FirebaseMessaging.getInstance().register())
                // The id that register() has just registered.
                Tasks.await(FirebaseInstallations.getInstance().id)
            }
            container.backend.registerDevice(installationId)
            Result.success()
        } catch (e: ExecutionException) {
            Log.w(TAG, "FCM registration failed", e)
            Result.retry()
        } catch (e: BackendException) {
            Log.w(TAG, "Device registration failed", e)
            if (e.isTransient) Result.retry() else Result.failure()
        }
    }

    companion object {
        private const val TAG = "RegisterDeviceWorker"

        fun enqueue(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                "register-device", ExistingWorkPolicy.REPLACE, networkWork<RegisterDeviceWorker>().build(),
            )
        }
    }
}
