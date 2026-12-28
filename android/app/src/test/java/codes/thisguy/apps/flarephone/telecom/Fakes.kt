package codes.thisguy.apps.flarephone.telecom

import codes.thisguy.apps.flarephone.AppNotifications
import codes.thisguy.apps.flarephone.MessageNotice
import codes.thisguy.apps.flarephone.backend.Account
import codes.thisguy.apps.flarephone.backend.BackendApi
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.backend.CallEvent
import codes.thisguy.apps.flarephone.backend.CallInfo
import codes.thisguy.apps.flarephone.backend.CallState
import codes.thisguy.apps.flarephone.backend.ChangesPage
import codes.thisguy.apps.flarephone.backend.DeclineRequest
import codes.thisguy.apps.flarephone.backend.DeviceRegistration
import codes.thisguy.apps.flarephone.backend.DtmfRequest
import codes.thisguy.apps.flarephone.backend.IceServer
import codes.thisguy.apps.flarephone.backend.IceServersResponse
import codes.thisguy.apps.flarephone.backend.LoginRequest
import codes.thisguy.apps.flarephone.backend.LoginResponse
import codes.thisguy.apps.flarephone.backend.MediaAnswerResponse
import codes.thisguy.apps.flarephone.backend.MediaOfferRequest
import codes.thisguy.apps.flarephone.backend.MediaRef
import codes.thisguy.apps.flarephone.backend.PlaceCallRequest
import codes.thisguy.apps.flarephone.backend.RenegotiateRequest
import codes.thisguy.apps.flarephone.backend.SendMessageRequest
import codes.thisguy.apps.flarephone.data.CallLogRepository
import codes.thisguy.apps.flarephone.data.CallRecord
import codes.thisguy.apps.flarephone.media.MediaConnectionState
import codes.thisguy.apps.flarephone.media.MediaEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow

fun networkError() = BackendException(0, BackendException.NETWORK, "offline")
fun notSupported() = BackendException(501, BackendException.NOT_SUPPORTED, "not supported")
fun callGone() = BackendException(409, BackendException.CALL_GONE, "gone")

/** Scriptable backend: records every call as "name:arg" and fails the methods named in [failures]. */
class FakeBackend : BackendApi {
    val log = mutableListOf<String>()
    val failures = mutableMapOf<String, BackendException>()

    /** Like [failures], but each entry fails only that many times. */
    val failTimes = mutableMapOf<String, Int>()
    var failWith: BackendException = networkError()
    val streams = mutableListOf<Channel<CallEvent>>()
    var streamsBroken = false
    var placeGate: CompletableDeferred<Unit>? = null
    val placedIds = mutableListOf<String>()
    var serverCall = CallInfo(
        callId = "c1", direction = CallDirection.INBOUND, lineId = "line", from = "+12025550101",
        to = "+12025550102", state = CallState.CONNECTING, startedAt = 0,
    )

    private fun record(name: String, arg: Any? = null) {
        log += if (arg == null) name else "$name:$arg"
        failures[name]?.let { throw it }
        val left = failTimes[name] ?: 0
        if (left > 0) {
            failTimes[name] = left - 1
            throw failWith
        }
    }

    fun count(name: String) = log.count { it == name || it.startsWith("$name:") }

    fun emit(event: CallEvent) {
        streams.last().trySend(event)
    }

    fun breakStream() {
        streams.last().close(networkError())
    }

    override suspend fun getIceServers(): IceServersResponse {
        record("getIceServers")
        return IceServersResponse(listOf(IceServer(listOf("stun:stun.example"))), 600)
    }

    override suspend fun placeCall(callId: String, request: PlaceCallRequest): CallInfo {
        placeGate?.await()
        placedIds += callId
        record("placeCall", request.to)
        return serverCall.copy(callId = callId, direction = CallDirection.OUTBOUND, state = CallState.DIALING)
    }

    override suspend fun getCall(callId: String): CallInfo {
        record("getCall", callId)
        return serverCall
    }

    override suspend fun offerMedia(callId: String, request: MediaOfferRequest): MediaAnswerResponse {
        record("offerMedia", "$callId/${request.session}/${request.sdpOffer}")
        return MediaAnswerResponse(request.session, "answer-for-${request.sdpOffer}")
    }

    override suspend fun renegotiateMedia(callId: String, request: RenegotiateRequest) =
        record("renegotiateMedia", "${request.session}/${request.sdpAnswer}")

    override suspend fun answerCall(callId: String): CallInfo {
        record("answerCall", callId)
        return serverCall
    }

    override suspend fun declineCall(callId: String, request: DeclineRequest) =
        record("declineCall", "$callId/${request.reason}")

    override suspend fun hangupCall(callId: String) = record("hangupCall", callId)
    override suspend fun sendDtmf(callId: String, request: DtmfRequest) = record("sendDtmf", request.digits)

    override fun callEvents(callId: String): Flow<CallEvent> = flow {
        log += "callEvents:$callId"
        if (streamsBroken) throw networkError()
        val channel = Channel<CallEvent>(Channel.UNLIMITED)
        streams += channel
        for (event in channel) emit(event)
    }

    override suspend fun login(request: LoginRequest): LoginResponse = error("unused")
    override suspend fun logout() = error("unused")
    override suspend fun getAccount(): Account = error("unused")
    override suspend fun registerDevice(installationId: String, registration: DeviceRegistration) = error("unused")
    override suspend fun getChanges(since: String?): ChangesPage = error("unused")
    override suspend fun sendMessage(messageId: String, request: SendMessageRequest) = error("unused")
    override suspend fun markRead(messageId: String) = error("unused")
    override suspend fun uploadMedia(bytes: ByteArray, contentType: String, fileName: String?): MediaRef =
        error("unused")
    override suspend fun downloadMedia(mediaId: String): ByteArray = error("unused")
}

class FakeMedia : MediaEngine {
    override val state = MutableStateFlow(MediaConnectionState.NEW)
    val log = mutableListOf<String>()
    var micEnabled = true
    var remoteEnabled = true
    var closed = false
    var failOffer = false
    var failRemoteOffer = false

    override suspend fun createPublishOffer(session: String, iceServers: List<IceServer>): String {
        if (failOffer) throw IllegalStateException("no microphone")
        log += "createPublishOffer:$session"
        return "offer"
    }

    override suspend fun setPublishAnswer(session: String, sdpAnswer: String) {
        log += "setPublishAnswer:$sdpAnswer"
    }

    override suspend fun acceptRemoteOffer(session: String, sdpOffer: String, iceServers: List<IceServer>): String {
        if (failRemoteOffer) throw IllegalStateException("bad offer")
        log += "acceptRemoteOffer:$session/$sdpOffer"
        return "answer-to-$sdpOffer"
    }

    override fun setMicrophoneEnabled(enabled: Boolean) {
        micEnabled = enabled
    }

    override fun setRemoteAudioEnabled(enabled: Boolean) {
        remoteEnabled = enabled
    }

    override fun close() {
        closed = true
    }
}

class FakeTelecom(override val telecomId: String = "telecom-uuid") : TelecomCallHandle {
    val log = mutableListOf<String>()
    var grant = true

    private fun record(entry: String): Boolean {
        log += entry
        return grant
    }

    override suspend fun answer() = record("answer")
    override suspend fun setActive() = record("setActive")
    override suspend fun setInactive() = record("setInactive")
    override suspend fun disconnect(cause: TelecomDisconnect) = record("disconnect:$cause")
    override suspend fun requestRoute(routeId: String) = record("route:$routeId")
    override fun setMicrophoneMuted(muted: Boolean) {
        log += "micMute:$muted"
    }
}

/** The call screen, resumed by default; [grant] is what Android says to the microphone. */
class FakeCallScreen : CallScreenHost {
    val resumed = MutableStateFlow(true)
    var grant = true
    var shown = 0
    var microphoneRequests = 0

    override fun showCallScreen() {
        shown++
    }

    override suspend fun enterMicrophone(): Boolean {
        resumed.first { it }
        microphoneRequests++
        return grant
    }
}

class FakeCallLog : CallLogRepository {
    val records = mutableListOf<CallRecord>()
    override val calls: Flow<List<CallRecord>> = emptyFlow()
    override suspend fun upsert(record: CallRecord) {
        records += record
    }
    override suspend fun findByTelecomId(telecomId: String) = records.firstOrNull { it.telecomId == telecomId }
    override suspend fun hasEnded(callId: String) = records.any { it.callId == callId && it.endedAt != null }
}

class FakeNotifications : AppNotifications {
    val missed = mutableListOf<String>()
    override var openConversationId: String? = null
    override fun ensureChannels() = Unit
    override fun showMissedCall(number: String, displayName: String?, callId: String) {
        missed += callId
    }
    override fun showMessages(conversationId: String, messages: List<MessageNotice>, group: Boolean) = Unit
    override fun cancelMessage(conversationId: String) = Unit
    override fun cancelAll() = Unit
}

fun ended(reason: CallEndReason) = CallEvent.State(CallState.ENDED, reason)
val connected = CallEvent.State(CallState.CONNECTED)
