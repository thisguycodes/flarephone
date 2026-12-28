package codes.thisguy.apps.flarephone.push

import android.annotation.SuppressLint
import codes.thisguy.apps.flarephone.DefaultAppContainer
import codes.thisguy.apps.flarephone.appContainer
import codes.thisguy.apps.flarephone.backend.PushPayload
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.runBlocking

/** Entry point for FCM data messages; see docs/backend-api.md for the payloads. */
@SuppressLint("MissingFirebaseInstanceTokenRefresh") // Registered by installation id: onRegistered replaces onNewToken.
class PhoneMessagingService : FirebaseMessagingService() {

    override fun onMessageReceived(message: RemoteMessage) {
        val push = PushPayload.decode(message.data) ?: return
        val handler = (applicationContext.appContainer as DefaultAppContainer).pushHandler
        // FCM keeps the process awake only until this returns. Nothing in there uses the network.
        runBlocking { handler.handle(push) }
    }

    /** FCM dropped pushes that waited too long. */
    override fun onDeletedMessages() = SyncWorker.enqueue(applicationContext)

    override fun onRegistered(installationId: String) = RegisterDeviceWorker.enqueue(applicationContext, installationId)
}
