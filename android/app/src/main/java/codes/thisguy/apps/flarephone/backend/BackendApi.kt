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
    /**
     * [BackendException.NOT_ALLOWED] if this Google account may not use the service. After
     * [BackendException.INTEGRITY_REQUIRED] the same request is repeated with the answer to
     * [BackendException.challenge].
     */
    suspend fun login(request: LoginRequest): LoginResponse
    /** Replaces the token by one the app has made. Repeating it is safe. */
    suspend fun renewToken(request: RenewRequest)
    /** Ends the token and the pushes to this device. Its queue stays. */
    suspend fun logout()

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

    // Queue
    /** Every change of what the app stores, oldest first, until [confirmQueue]. */
    suspend fun readQueue(request: QueueRequest): QueuePage
    /** Deletes this device's entries up to a number, with their files. */
    suspend fun confirmQueue(request: ConfirmRequest): ConfirmReply
    /** Copies what other devices of this person have not confirmed to the end of this one's queue. */
    suspend fun adoptQueues(request: AdoptRequest)
    /** File [position] of the message in entry [number]. A 404 means that it will never come. */
    suspend fun downloadFile(number: Long, position: Int): SealedFile

    // Messaging
    /** Sends under [messageId], a new UUID. Only a higher [SendMessageRequest.attempt] sends it again. */
    suspend fun sendMessage(messageId: String, request: SendMessageRequest, files: List<MessageFile>): Receipt
    /** Tells the other devices what has been read here. */
    suspend fun markRead(request: ReadRequest): Receipt
}
