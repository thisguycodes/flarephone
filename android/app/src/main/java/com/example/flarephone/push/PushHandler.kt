package com.example.flarephone.push

import com.example.flarephone.backend.PushPayload
import com.example.flarephone.data.CallLogRepository
import com.example.flarephone.data.ContactNames
import com.example.flarephone.data.SessionRepository
import com.example.flarephone.data.accepts
import com.example.flarephone.telecom.CallManager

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
