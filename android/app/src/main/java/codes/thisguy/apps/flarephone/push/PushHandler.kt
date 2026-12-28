package codes.thisguy.apps.flarephone.push

import codes.thisguy.apps.flarephone.backend.PushPayload
import codes.thisguy.apps.flarephone.data.CallLogRepository
import codes.thisguy.apps.flarephone.data.ContactNames
import codes.thisguy.apps.flarephone.data.SessionRepository
import codes.thisguy.apps.flarephone.data.accepts
import codes.thisguy.apps.flarephone.telecom.CallManager

/** The one way a push enters the app, from FCM and from the mock backend. */
class PushHandler(
    private val session: SessionRepository,
    private val callManager: CallManager,
    private val callLog: CallLogRepository,
    private val contactNames: ContactNames,
    private val requestSync: () -> Unit,
) {
    suspend fun handle(push: PushPayload) {
        if (!session.accepts(push)) return
        when (push) {
            is PushPayload.IncomingCall -> {
                // FCM may deliver twice; ringing again would overwrite the record of the call.
                if (callLog.hasEnded(push.callId)) return
                // Before the call exists: its ringing notification is posted only once.
                val name = contactNames.nameFor(push.from) ?: push.displayName
                callManager.onIncomingCallPush(push.copy(displayName = name))
            }
            is PushPayload.Message -> requestSync()
        }
    }
}
