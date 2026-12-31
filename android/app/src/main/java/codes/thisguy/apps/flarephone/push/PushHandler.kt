package codes.thisguy.apps.flarephone.push

import android.util.Log
import codes.thisguy.apps.flarephone.backend.PushPayload
import codes.thisguy.apps.flarephone.backend.TokenStore
import codes.thisguy.apps.flarephone.data.CallDao
import codes.thisguy.apps.flarephone.data.ContactNames
import codes.thisguy.apps.flarephone.data.SessionRepository
import codes.thisguy.apps.flarephone.data.SessionState
import java.security.GeneralSecurityException

/** The one way a push enters the app, from FCM and from the mock backend. */
class PushHandler(
    private val session: SessionRepository,
    private val tokenStore: TokenStore,
    private val calls: CallDao,
    private val contactNames: ContactNames,
    /** Gets the call and the contact name of the caller. */
    private val ring: suspend (PushPayload.IncomingCall, String?) -> Unit,
    private val requestSync: () -> Unit,
) {
    /** [payload] is still encrypted. */
    suspend fun handle(payload: String) {
        if (session.state.value !is SessionState.LoggedIn) return
        when (val push = decrypt(payload)) {
            is PushPayload.IncomingCall -> {
                // FCM may deliver twice; ringing again would overwrite the record of the call.
                if (calls.byIds(listOf(push.callId)).isNotEmpty()) return
                // Before the call exists: its ringing notification is posted only once.
                ring(push, contactNames.nameFor(push.from))
            }
            PushPayload.Changes -> requestSync()
            null -> Unit
        }
    }

    /**
     * Null for a push this sign-in cannot use: of a type this version does not know, or encrypted for
     * somebody who signed out here while offline, whose registration may still be alive.
     */
    private fun decrypt(payload: String): PushPayload? = try {
        tokenStore.login?.let { PushPayload.decrypt(payload, it.pushKey) }
    } catch (e: GeneralSecurityException) {
        ignored(e)
    } catch (e: IllegalArgumentException) { // Not base64, or not the expected JSON.
        ignored(e)
    }

    private fun ignored(e: Exception): PushPayload? {
        // The message of the exception can quote the payload.
        Log.w("PushHandler", "Push ignored: ${e.javaClass.simpleName}")
        return null
    }
}
