package codes.thisguy.apps.flarephone.push

import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.Identity
import codes.thisguy.apps.flarephone.backend.Push
import codes.thisguy.apps.flarephone.backend.QueueItem
import codes.thisguy.apps.flarephone.backend.Sealing
import codes.thisguy.apps.flarephone.backend.open
import codes.thisguy.apps.flarephone.data.PhoneDatabase
import codes.thisguy.apps.flarephone.data.ContactNames
import codes.thisguy.apps.flarephone.data.QueueStore
import codes.thisguy.apps.flarephone.data.SessionRepository
import codes.thisguy.apps.flarephone.data.SessionState

/** The one way a push enters the app, from FCM and from the mock backend. It never uses the network. */
class PushHandler(
    private val session: SessionRepository,
    private val identity: Identity,
    private val phone: PhoneDatabase,
    private val queue: QueueStore,
    private val contactNames: ContactNames,
    /** Gets the call and the contact name of the caller. Only a push makes the phone ring, never the queue. */
    private val ring: suspend (QueueItem.CallStarted, String?) -> Unit,
    /** Everything at the backend is known here. */
    private val upToDate: () -> Unit,
    private val requestSync: () -> Unit,
) {
    /** [data] as in [Push.parse]. */
    suspend fun handle(data: Map<String, String>) {
        val push = Push.parse(data) ?: return
        // The registration of an earlier sign-in may still be alive.
        if (push.deviceId != identity.deviceId || session.state.value !is SessionState.LoggedIn) return
        val item = identity.key(push.entry.keyId)?.open<QueueItem>(push.entry.payload, Sealing.ENTRY)
        // Before anything is stored: ringing cannot wait, and needs neither the entries that may be missing nor the messages.
        if (item is QueueItem.CallStarted && rings(item)) ring(item, contactNames.nameFor(item.remoteNumber))
        val inOrder = queue.accept(push.entry)
        if (inOrder) upToDate()
        // Fetches what is missing and confirms what is here.
        requestSync()
    }

    /** FCM may deliver twice, or after the end has come another way, which waits for a day. Without a token nobody can answer here. */
    private suspend fun rings(call: QueueItem.CallStarted) =
        call.direction == CallDirection.INBOUND && identity.token.value != null &&
            phone.waitingDao().ofCall(call.callId).none { it.item is QueueItem.CallEnded }
}
