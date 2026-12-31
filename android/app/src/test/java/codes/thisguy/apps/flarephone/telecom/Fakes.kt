package codes.thisguy.apps.flarephone.telecom

import android.telecom.DisconnectCause
import codes.thisguy.apps.flarephone.AppNotifications
import codes.thisguy.apps.flarephone.MessageNotice
import codes.thisguy.apps.flarephone.Notice
import codes.thisguy.apps.flarephone.backend.AdoptRequest
import codes.thisguy.apps.flarephone.backend.BackendApi
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.backend.CallEvent
import codes.thisguy.apps.flarephone.backend.CallState
import codes.thisguy.apps.flarephone.backend.ConfirmReply
import codes.thisguy.apps.flarephone.backend.ConfirmRequest
import codes.thisguy.apps.flarephone.backend.DtmfRequest
import codes.thisguy.apps.flarephone.backend.HangupRequest
import codes.thisguy.apps.flarephone.backend.LoginRequest
import codes.thisguy.apps.flarephone.backend.LoginResponse
import codes.thisguy.apps.flarephone.backend.MessageFile
import codes.thisguy.apps.flarephone.backend.PlaceCallRequest
import codes.thisguy.apps.flarephone.backend.QueuePage
import codes.thisguy.apps.flarephone.backend.QueueRequest
import codes.thisguy.apps.flarephone.backend.ReadRequest
import codes.thisguy.apps.flarephone.backend.Receipt
import codes.thisguy.apps.flarephone.backend.RenewRequest
import codes.thisguy.apps.flarephone.backend.SdpAnswer
import codes.thisguy.apps.flarephone.backend.SdpOffer
import codes.thisguy.apps.flarephone.backend.SealedFile
import codes.thisguy.apps.flarephone.backend.SendMessageRequest
import codes.thisguy.apps.flarephone.data.CallDao
import codes.thisguy.apps.flarephone.data.CallEnd
import codes.thisguy.apps.flarephone.data.CallRecord
import codes.thisguy.apps.flarephone.data.CallStart
import codes.thisguy.apps.flarephone.media.MediaEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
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

    override suspend fun placeCall(callId: String, request: PlaceCallRequest): SdpAnswer {
        placeGate?.await()
        placedIds += callId
        record("placeCall", "${request.to}/${request.sdpOffer}")
        return SdpAnswer("answer-for-${request.sdpOffer}")
    }

    override suspend fun answerCall(callId: String, offer: SdpOffer): SdpAnswer {
        record("answerCall", "$callId/${offer.sdpOffer}")
        return SdpAnswer("answer-for-${offer.sdpOffer}")
    }

    override suspend fun answerMedia(callId: String, answer: SdpAnswer) = record("answerMedia", answer.sdpAnswer)

    override suspend fun hangupCall(callId: String, request: HangupRequest) =
        record("hangupCall", callId + (request.reason?.let { "/$it" } ?: ""))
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
    override suspend fun sendMessage(messageId: String, request: SendMessageRequest, files: List<MessageFile>) = error("unused")
    override suspend fun renewToken(request: RenewRequest) = error("unused")
    override suspend fun readQueue(request: QueueRequest): QueuePage = error("unused")
    override suspend fun confirmQueue(request: ConfirmRequest): ConfirmReply = error("unused")
    override suspend fun adoptQueues(request: AdoptRequest) = error("unused")
    override suspend fun downloadFile(number: Long, position: Int): SealedFile = error("unused")
    override suspend fun markRead(request: ReadRequest): Receipt = error("unused")
}

class FakeMedia : MediaEngine {
    override val connected = MutableStateFlow(false)
    val log = mutableListOf<String>()
    var micEnabled = true
    var remoteEnabled = true
    var closed = false
    var failOffer = false
    var failRemoteOffer = false
    var connects = true

    override suspend fun createPublishOffer(): String {
        if (failOffer) throw IllegalStateException("no microphone")
        log += "createPublishOffer"
        return "offer"
    }

    override suspend fun setPublishAnswer(sdpAnswer: String) {
        log += "setPublishAnswer:$sdpAnswer"
        connected.value = connects
    }

    override suspend fun acceptRemoteOffer(sdpOffer: String): String {
        if (failRemoteOffer) throw IllegalStateException("bad offer")
        log += "acceptRemoteOffer:$sdpOffer"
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
    override suspend fun disconnect(cause: Int) = record("disconnect:${CAUSES[cause]}")
    override suspend fun requestRoute(routeId: String) = record("route:$routeId")
    override suspend fun setMuted(muted: Boolean) = record("setMuted:$muted")

    private companion object {
        val CAUSES = mapOf(
            DisconnectCause.LOCAL to "LOCAL", DisconnectCause.REMOTE to "REMOTE",
            DisconnectCause.REJECTED to "REJECTED", DisconnectCause.MISSED to "MISSED",
        )
    }
}

/** The call screen is resumed by default; [grant] is what Android says to the microphone. */
class FakeCallHost : CallHost {
    var ready = true
    var allowService = true
    var serviceStarts = 0
    val resumed = MutableStateFlow(true)
    var grant = true
    var shown = 0
    var microphoneRequests = 0

    override fun isReady() = ready

    override fun startCallService(): Boolean {
        serviceStarts++
        return allowService
    }

    override fun showCallScreen() {
        shown++
    }

    override suspend fun enterMicrophone(): Boolean {
        resumed.first { it }
        microphoneRequests++
        return grant
    }
}

class FakeCallDao : CallDao {
    private val starts = mutableMapOf<String, CallStart>()
    private val ends = mutableMapOf<String, CallEnd>()

    /** All that have begun, and those that are over. */
    val started get() = starts.values.map { start ->
        val end = ends[start.callId]
        with(start) {
            CallRecord(callId, telecomId, lineId, direction, remoteNumber, startedAt, end?.answeredAt, end?.endedAt, end?.endReason)
        }
    }
    val records get() = started.filter { it.callId in ends }

    override fun observeAll(): Flow<List<CallRecord>> = error("unused")
    override suspend fun all(): List<CallRecord> = error("unused")
    override suspend fun byTelecomId(telecomId: String): CallStart? = error("unused")
    override suspend fun byId(callId: String) = started.find { it.callId == callId }
    override suspend fun hasEnded(callId: String) = callId in ends
    override suspend fun upsertStart(start: CallStart) {
        starts[start.callId] = start
    }
    override suspend fun insertStart(start: CallStart) {
        starts.putIfAbsent(start.callId, start)
    }
    override suspend fun setTelecomId(callId: String, telecomId: String) {
        starts.computeIfPresent(callId) { _, start -> start.copy(telecomId = telecomId) }
    }
    override suspend fun insertEnd(end: CallEnd): Long = if (ends.putIfAbsent(end.callId, end) == null) 1 else -1
    override suspend fun updateEnd(end: CallEnd) {
        ends[end.callId] = end
    }
}

class FakeNotifications : AppNotifications {
    val missed = mutableListOf<String>()
    override var openConversationId: String? = null
    override fun ensureChannels() = Unit
    override fun showMissedCall(call: CallRecord, name: String?) {
        missed += call.callId
    }
    override fun showMessages(conversationId: String, messages: List<MessageNotice>, group: Boolean) = Unit
    override fun cancelMessage(conversationId: String) = Unit
    override fun showNotice(notice: Notice, time: Long) = Unit
    override fun cancelNotice(notice: Notice) = Unit
}

fun ended(reason: CallEndReason) = CallEvent.State(CallState.ENDED, reason)
val connected = CallEvent.State(CallState.CONNECTED)
