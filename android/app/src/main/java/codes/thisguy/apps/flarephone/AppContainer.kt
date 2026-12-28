package codes.thisguy.apps.flarephone

import android.content.Context
import codes.thisguy.apps.flarephone.backend.BackendApi
import codes.thisguy.apps.flarephone.backend.TokenStore
import codes.thisguy.apps.flarephone.data.CallLogRepository
import codes.thisguy.apps.flarephone.data.ChangeSync
import codes.thisguy.apps.flarephone.data.ContactNames
import codes.thisguy.apps.flarephone.data.MessageRepository
import codes.thisguy.apps.flarephone.data.SessionRepository
import codes.thisguy.apps.flarephone.media.MediaEngineFactory
import codes.thisguy.apps.flarephone.telecom.CallManager
import codes.thisguy.apps.flarephone.telecom.CallingSetup
import kotlinx.coroutines.CoroutineScope

/**
 * Manual dependency container, created once in [PhoneApplication]. Each member is built by the
 * package that owns it; see `DefaultAppContainer`.
 */
interface AppContainer {
    val appContext: Context
    /** Process-lifetime scope (SupervisorJob + Dispatchers.Default). */
    val appScope: CoroutineScope
    val tokenStore: TokenStore
    val backend: BackendApi
    val session: SessionRepository
    val callLog: CallLogRepository
    val messages: MessageRepository
    val changeSync: ChangeSync
    val contactNames: ContactNames
    val mediaEngineFactory: MediaEngineFactory
    val callManager: CallManager
    val callingSetup: CallingSetup
    val notifications: AppNotifications
}

/** A message to announce. [name] is the sender's contact name. */
data class MessageNotice(val from: String, val name: String?, val text: String, val sentAt: Long)

/** Non-call notifications; implemented in the `push` package. */
interface AppNotifications {
    /** The thread on screen: its messages are not announced. Reset by [cancelAll]. */
    var openConversationId: String?

    fun ensureChannels()
    fun showMissedCall(number: String, displayName: String?, callId: String)

    /** Adds [messages], oldest first, to the notification of their conversation. */
    fun showMessages(conversationId: String, messages: List<MessageNotice>, group: Boolean)
    fun cancelMessage(conversationId: String)

    /** Removes every missed-call and message notification (the signed-in user is gone). */
    fun cancelAll()
}

val Context.appContainer: AppContainer
    get() = (applicationContext as PhoneApplication).container
