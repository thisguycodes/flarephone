package codes.thisguy.apps.flarephone.backend

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * The complete app-facing backend contract (docs/backend-api.yaml). The server is not part of
 * this repository. Implementations: `RetrofitBackendApi` (prod flavor) and `FakeBackendApi`
 * (mock flavor). Every suspend function throws [BackendException] on failure.
 *
 * The app chooses the ids of the calls and messages it creates, so repeating a request is safe.
 */
interface BackendApi {
    // Auth / account
    suspend fun login(request: LoginRequest): LoginResponse
    /** Revokes the token and the push registration of this device. */
    suspend fun logout()
    suspend fun getAccount(): Account
    suspend fun registerDevice(installationId: String, registration: DeviceRegistration)
    suspend fun getIceServers(): IceServersResponse

    // Calls
    /** Creates the call under [callId], a new UUID. Repeating it returns the same call. */
    suspend fun placeCall(callId: String, request: PlaceCallRequest): CallInfo
    suspend fun getCall(callId: String): CallInfo
    /** Publishes one WebRTC session of the call; the backend proxies the SFU. Each session is offered once. */
    suspend fun offerMedia(callId: String, request: MediaOfferRequest): MediaAnswerResponse
    /** Repeating the identical answer succeeds. */
    suspend fun renegotiateMedia(callId: String, request: RenegotiateRequest)
    /** Repeating it on the device that answered succeeds. [BackendException.CALL_GONE] if it no longer rings. */
    suspend fun answerCall(callId: String): CallInfo
    suspend fun declineCall(callId: String, request: DeclineRequest)
    /** Ends a call in any state. Succeeds for an unknown id too; a late [placeCall] then does not dial. */
    suspend fun hangupCall(callId: String)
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
    /** Sends under [messageId], a new UUID. Repeating it sends nothing. */
    suspend fun sendMessage(messageId: String, request: SendMessageRequest)
    /** Marks the conversation of [messageId] as read up to that message. */
    suspend fun markRead(messageId: String)
    suspend fun uploadMedia(bytes: ByteArray, contentType: String, fileName: String?): MediaRef
    suspend fun downloadMedia(mediaId: String): ByteArray
}

/** The device token. Null when signed out. */
interface TokenStore {
    val token: StateFlow<String?>
    fun save(token: String)
    fun clear()
}
