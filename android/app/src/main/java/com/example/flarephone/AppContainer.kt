package com.example.flarephone

import android.content.Context
import com.example.flarephone.backend.BackendApi
import com.example.flarephone.backend.TokenStore
import com.example.flarephone.data.CallLogRepository
import com.example.flarephone.data.ChangeSync
import com.example.flarephone.data.ContactNames
import com.example.flarephone.data.MessageRepository
import com.example.flarephone.data.SessionRepository
import com.example.flarephone.media.MediaEngineFactory
import com.example.flarephone.telecom.CallManager
import com.example.flarephone.telecom.CallingSetup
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
