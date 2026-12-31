package codes.thisguy.apps.flarephone.push

import android.annotation.SuppressLint
import codes.thisguy.apps.flarephone.appContainer
import codes.thisguy.apps.flarephone.backend.PushPayload
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.runBlocking

/** Entry point for FCM data messages; see docs/backend-api.yaml for the payloads. */
@SuppressLint("MissingFirebaseInstanceTokenRefresh") // Registered by installation id, at every start.
class PhoneMessagingService : FirebaseMessagingService() {

    override fun onMessageReceived(message: RemoteMessage) {
        val payload = message.data[PushPayload.DATA_KEY] ?: return
        // FCM keeps the process awake only until this returns. Nothing in there uses the network.
        runBlocking { applicationContext.appContainer.pushHandler.handle(payload) }
    }

    /** FCM dropped pushes that waited too long. */
    override fun onDeletedMessages() = SyncWorker.enqueue(applicationContext)
}
