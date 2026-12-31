package codes.thisguy.apps.flarephone.push

import codes.thisguy.apps.flarephone.backend.CallAlert
import codes.thisguy.apps.flarephone.backend.Identity
import codes.thisguy.apps.flarephone.backend.Push
import codes.thisguy.apps.flarephone.backend.Sealing
import codes.thisguy.apps.flarephone.backend.open
import codes.thisguy.apps.flarephone.data.AppDatabase
import codes.thisguy.apps.flarephone.data.Attachment.Place
import codes.thisguy.apps.flarephone.data.ContactNames
import codes.thisguy.apps.flarephone.data.QueueStore
import codes.thisguy.apps.flarephone.data.SessionRepository
import codes.thisguy.apps.flarephone.data.SessionState

/** The one way a push enters the app, from FCM and from the mock backend. It never uses the network. */
class PushHandler(
    private val session: SessionRepository,
    private val identity: Identity,
    private val db: AppDatabase,
    private val queue: QueueStore,
    private val contactNames: ContactNames,
    /** Gets the call and the contact name of the caller. */
    private val ring: suspend (CallAlert, String?) -> Unit,
    /** Everything at the backend is known here. */
    private val upToDate: suspend () -> Unit,
    private val requestSync: () -> Unit,
    private val reportUnreadableCall: () -> Unit,
) {
    /** [data] as in [Push.parse]. */
    suspend fun handle(data: Map<String, String>) {
        val push = Push.parse(data) ?: return
        // The registration of an earlier sign-in may still be alive.
        if (push.deviceId != identity.deviceId || session.state.value !is SessionState.LoggedIn) return
        when (push) {
            is Push.Entry -> {
                val inOrder = queue.accept(push.entry)
                if (inOrder) upToDate()
                if (!inOrder || db.messageDao().withFiles(Place.AT_SERVER.name).isNotEmpty()) requestSync()
            }
            is Push.Call -> {
                val call = identity.open<CallAlert>(push.keyId, push.call, Sealing.CALL) ?: return reportUnreadableCall()
                // FCM may deliver twice; ringing again would overwrite the record of the call.
                if (db.callDao().byIds(listOf(call.callId)).isEmpty()) {
                    // Before the call exists: its ringing notification is posted only once.
                    ring(call, contactNames.nameFor(call.from))
                }
                val last = db.stateDao().get()?.last ?: return
                if (call.last > last) requestSync()
            }
        }
    }
}
