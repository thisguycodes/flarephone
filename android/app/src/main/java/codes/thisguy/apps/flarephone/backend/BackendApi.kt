package codes.thisguy.apps.flarephone.backend

import kotlinx.coroutines.flow.Flow

/**
 * The complete app-facing backend contract (docs/backend-api.yaml). The server is not part of
 * this repository. Implementations: `RetrofitBackendApi` (prod flavor) and `FakeBackendApi`
 * (mock flavor). Every suspend function throws [BackendException] on failure.
 *
 * The app chooses the ids of the calls and messages it creates, so repeating a request is safe.
 */
interface BackendApi {
    // Auth / account
    /** [BackendException.NOT_ALLOWED] if this Google account may not use the service. */
    suspend fun login(request: LoginRequest): LoginResponse
    /** Revokes the token and the push registration of this device. */
    suspend fun logout()
    suspend fun getAccount(): Account
    suspend fun registerDevice(installationId: String)

    // Calls
    /** Creates the call under [callId], a new UUID. Repeating it returns the same answer. */
    suspend fun placeCall(callId: String, request: PlaceCallRequest): SdpAnswer
    /**
     * Repeating it on the device that answered returns the same answer. [BackendException.CALL_GONE]
     * if the call no longer rings.
     */
    suspend fun answerCall(callId: String, offer: SdpOffer): SdpAnswer
    /** The reply to [CallEvent.MediaOffer]. Repeating the identical answer succeeds. */
    suspend fun answerMedia(callId: String, answer: SdpAnswer)
    /** Ends or declines a call in any state. Succeeds for an unknown id too; a late [placeCall] then does not dial. */
    suspend fun hangupCall(callId: String, request: HangupRequest)
    /** May throw [BackendException.NOT_SUPPORTED] (501). */
    suspend fun sendDtmf(callId: String, request: DtmfRequest)
    /**
     * Live events of one call (WebSocket), available from `ringing` on. The first event after each
     * collect is the current state. Completes after `ended`, fails with [BackendException] otherwise.
     */
    fun callEvents(callId: String): Flow<CallEvent>

    // Change feed and messaging
    /** What changed after the cursor [since]; null starts from the beginning. */
    suspend fun getChanges(since: String?): ChangesPage
    /** Sends under [messageId], a new UUID. Repeating it only sends again if the message has failed. */
    suspend fun sendMessage(messageId: String, request: SendMessageRequest, files: List<MessageFile>)
    /** Where Coil loads an attachment from. */
    fun mediaUrl(mediaId: String): String
}

/** Keeps what the sign-in returned: the device token and the key of the pushes. Never log either. */
interface TokenStore {
    /** Null when signed out. */
    var login: LoginResponse?
}
