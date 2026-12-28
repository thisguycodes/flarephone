package codes.thisguy.apps.flarephone.push

import android.content.Context
import android.util.Log
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Turns FCM delivery for this installation on while a user is signed in and off afterwards, so
 * that a registration the backend still holds rings nobody. Without Firebase (no
 * google-services.json) it does nothing.
 */
object PushRegistrar {
    private const val TAG = "PushRegistrar"
    private const val UNREGISTER_TIMEOUT_MS = 10_000L

    /**
     * One attempt; false if it failed. FCM reports the registration to
     * [PhoneMessagingService.onRegistered], also if there was one already.
     */
    suspend fun register(context: Context): Boolean {
        val task = messaging(context)?.register() ?: return true
        task.join()
        if (!task.isSuccessful) Log.w(TAG, "FCM registration failed", task.exception)
        return task.isSuccessful
    }

    /** Waits for FCM: a [register] that overtakes this would lose the new registration again. */
    suspend fun unregister(context: Context) {
        val task = messaging(context)?.unregister() ?: return
        withTimeoutOrNull(UNREGISTER_TIMEOUT_MS) { task.join() }
    }

    private suspend fun Task<*>.join() =
        suspendCancellableCoroutine { done -> addOnCompleteListener { done.resume(Unit) } }

    private fun messaging(context: Context): FirebaseMessaging? =
        if (FirebaseApp.getApps(context).isEmpty()) null else FirebaseMessaging.getInstance()
}
