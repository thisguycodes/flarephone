package codes.thisguy.apps.flarephone.push

import codes.thisguy.apps.flarephone.backend.PushPayload
import codes.thisguy.apps.flarephone.data.CallDao
import codes.thisguy.apps.flarephone.data.ContactNames
import codes.thisguy.apps.flarephone.data.SessionRepository
import codes.thisguy.apps.flarephone.data.SessionState
import codes.thisguy.apps.flarephone.telecom.CallManager

/** The one way a push enters the app, from FCM and from the mock backend. */
class PushHandler(
    private val session: SessionRepository,
    private val callManager: CallManager,
    private val calls: CallDao,
    private val contactNames: ContactNames,
    private val requestSync: () -> Unit,
) {
    suspend fun handle(push: PushPayload) {
        val user = (session.state.value as? SessionState.LoggedIn)?.account ?: return
        when (push) {
            is PushPayload.IncomingCall -> {
                // The installation may still be registered for somebody who signed out while offline.
                if (push.userId != user.userId) return
                // FCM may deliver twice; ringing again would overwrite the record of the call.
                if (calls.hasEnded(push.callId)) return
                // Before the call exists: its ringing notification is posted only once.
                callManager.onIncomingCallPush(push, contactNames.nameFor(push.from))
            }
            PushPayload.Message -> requestSync()
        }
    }
}
