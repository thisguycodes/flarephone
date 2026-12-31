package codes.thisguy.apps.flarephone.backend

import codes.thisguy.apps.flarephone.media.LoopbackRemotePeer
import java.io.File
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch

/**
 * In-memory backend for the mock flavor: one account with two lines, scripted calls and message
 * delivery. The history comes from the [SeedBackup].
 *
 * Numbers with scripted behaviour when dialled: [NUMBER_CALLS_BACK], [NUMBER_BUSY],
 * [NUMBER_NO_ANSWER]; when texted: [NUMBER_UNDELIVERABLE].
 */
class FakeBackendApi(
    private val scope: CoroutineScope,
    /** The far side of a call's media: stands in for the SFU. */
    private val remotePeerFactory: () -> LoopbackRemotePeer,
    folder: File,
    now: () -> Long = System::currentTimeMillis,
) : BackendApi, PushSource {

    /** What a new event stream starts with: the current state, and the offer nobody has answered yet. */
    private data class Live(val state: CallEvent.State, val offer: CallEvent.MediaOffer? = null)

    private class FakeCall(var info: CallInfo, state: CallState) {
        val live = MutableStateFlow(Live(CallEvent.State(state, info.endReason)))
        val state: CallState get() = live.value.state.state
        var peer: LoopbackRemotePeer? = null
        /** The answers given and received, for repeated requests. */
        var publishAnswer: SdpAnswer? = null
        var subscribeAnswer: SdpAnswer? = null
        var script: Job? = null

        fun enter(state: CallState) {
            live.value = live.value.copy(state = CallEvent.State(state))
        }
    }

    private val lock = Any()
    private val calls = LinkedHashMap<String, FakeCall>()

    /** Hung up before they were placed. */
    private val hungUpIds = HashSet<String>()
    private val messages = HashMap<String, Message>()

    private val _pushes =
        MutableSharedFlow<Map<String, String>>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** What FCM would deliver; route it through the same handler as real pushes. */
    override val pushes: SharedFlow<Map<String, String>> = _pushes.asSharedFlow()
    private val queues = FakeQueues(File(folder, "mock-server.json"), LINES, now) { _pushes.tryEmit(it) }

    // ---- Auth / account -----------------------------------------------------------------------

    override suspend fun login(request: LoginRequest): LoginResponse {
        delay(LATENCY_MS)
        return LoginResponse(queues.signIn(request.deviceId, request.publicKey))
    }

    override suspend fun renewToken(request: RenewRequest) {
        delay(LATENCY_MS)
        queues.renew(request.nextToken)
    }

    override suspend fun logout() {
        delay(LATENCY_MS)
        queues.signOut()
    }

    // ---- Calls --------------------------------------------------------------------------------

    override suspend fun placeCall(callId: String, request: PlaceCallRequest): SdpAnswer {
        delay(LATENCY_MS)
        val call = synchronized(lock) {
            calls[callId]?.let { return@synchronized it }
            if (callId in hungUpIds) throw callGone()
            val line = lineOrThrow(request.lineId)
            if (request.to.isBlank()) throw invalid("missing destination")
            if (activeCallLocked() != null) throw BackendException(409, BackendException.LINE_BUSY, "another call is in progress")
            val call = newCallLocked(callId, CallDirection.OUTBOUND, line, from = line.number, to = request.to, CallState.DIALING)
            call.script = scope.launch {
                when (request.to) {
                    NUMBER_BUSY -> {
                        delay(BUSY_MS)
                        end(call, CallEndReason.BUSY)
                    }
                    NUMBER_NO_ANSWER -> {
                        delay(RING_MS)
                        end(call, CallEndReason.TIMEOUT)
                    }
                    else -> {
                        delay(ANSWER_MS)
                        connect(call)
                    }
                }
            }
            call
        }
        return publish(call, request.sdpOffer)
    }

    override suspend fun answerCall(callId: String, offer: SdpOffer): SdpAnswer {
        delay(LATENCY_MS)
        val call = synchronized(lock) { liveCallOrThrow(callId) }
        val answer = publish(call, offer.sdpOffer)
        synchronized(lock) {
            if (call.state != CallState.RINGING) return answer
            call.enter(CallState.CONNECTING)
            call.script?.cancel() // the ring timeout
            call.script = scope.launch {
                delay(CONNECT_MS)
                connect(call)
            }
        }
        return answer
    }

    private suspend fun publish(call: FakeCall, sdpOffer: String): SdpAnswer {
        call.publishAnswer?.let { return it }
        val peer = peerOrThrow(call.info.callId)
        return SdpAnswer(negotiate { peer.answerPublishOffer(sdpOffer) }).also { call.publishAnswer = it }
    }

    override suspend fun answerMedia(callId: String, answer: SdpAnswer) {
        delay(LATENCY_MS)
        val call = synchronized(lock) { liveCallOrThrow(callId) }
        if (call.subscribeAnswer == answer) return
        val peer = peerOrThrow(callId)
        negotiate { peer.setSubscribeAnswer(answer.sdpAnswer) }
        synchronized(lock) {
            call.subscribeAnswer = answer
            call.live.value = call.live.value.copy(offer = null)
        }
    }

    override suspend fun hangupCall(callId: String, request: HangupRequest) {
        delay(LATENCY_MS)
        val call = synchronized(lock) { calls[callId].also { if (it == null) hungUpIds += callId } } ?: return
        val info = call.info
        val reason = when (request.reason) {
            HangupReason.DECLINED -> CallEndReason.DECLINED
            HangupReason.BUSY -> CallEndReason.BUSY
            HangupReason.FAILED -> CallEndReason.FAILED
            // An inbound call that is still pending cannot be hung up, only rejected.
            null -> if (call.state == CallState.RINGING) CallEndReason.DECLINED else CallEndReason.LOCAL_HANGUP
        }
        if (end(call, reason) && info.direction == CallDirection.OUTBOUND && info.to == NUMBER_CALLS_BACK) {
            scope.launch {
                delay(CALL_BACK_MS)
                simulateIncomingCall(NUMBER_CALLS_BACK)
            }
        }
    }

    override suspend fun sendDtmf(callId: String, request: DtmfRequest) {
        delay(LATENCY_MS)
        synchronized(lock) { liveCallOrThrow(callId) }
    }

    override fun callEvents(callId: String): Flow<CallEvent> = flow {
        val call = synchronized(lock) { callOrThrow(callId) }
        var last: Live? = null
        emitAll(
            call.live.transformWhile { now ->
                if (now.state != last?.state) emit(now.state)
                if (now.offer != null && now.offer != last?.offer) emit(now.offer)
                last = now
                now.state.state != CallState.ENDED
            },
        )
    }

    /**
     * Rings the first line from [from]. Pushes a [CallAlert] and ends the call with
     * `timeout` after [RING_MS] if nobody answers. While another call is up, the caller gets busy and
     * the app learns of the missed call only from the queue.
     */
    fun simulateIncomingCall(from: String = "+12025550123"): String {
        val line = LINES.first()
        return synchronized(lock) {
            if (activeCallLocked() != null) {
                val missed = newCallLocked(newId(), CallDirection.INBOUND, line, from, line.number, CallState.ENDED)
                missed.info = missed.info.copy(endReason = CallEndReason.BUSY, endedAt = missed.info.startedAt)
                endedLocked(missed)
                return@synchronized missed.info.callId
            }
            val call = newCallLocked(newId(), CallDirection.INBOUND, line, from, line.number, CallState.RINGING)
            val info = call.info
            queues.ring(info.callId, info.lineId, info.from)
            call.script = scope.launch {
                delay(RING_MS)
                end(call, CallEndReason.TIMEOUT)
            }
            info.callId
        }
    }

    private suspend fun connect(call: FakeCall) {
        val connected = synchronized(lock) {
            if (call.state == CallState.ENDED) return@synchronized false
            call.info = call.info.copy(answeredAt = System.currentTimeMillis())
            call.enter(CallState.CONNECTED)
            true
        }
        if (!connected) return
        try {
            val offer = peerOrThrow(call.info.callId).createSubscribeOffer()
            synchronized(lock) { call.live.value = call.live.value.copy(offer = CallEvent.MediaOffer(offer)) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            end(call, CallEndReason.FAILED)
        }
    }

    /** Returns false if the call had already ended. Never suspends: scripts call it last. */
    private fun end(call: FakeCall, reason: CallEndReason): Boolean {
        val peer = synchronized(lock) {
            if (call.state == CallState.ENDED) return false
            call.info = call.info.copy(endReason = reason, endedAt = System.currentTimeMillis())
            call.live.value = Live(CallEvent.State(CallState.ENDED, reason))
            endedLocked(call)
            call.script?.cancel()
            call.script = null
            call.peer.also { call.peer = null }
        }
        peer?.close()
        return true
    }

    private fun endedLocked(call: FakeCall) {
        queues.put(QueueItem.EndedCall(call.info))
    }

    private fun newCallLocked(
        callId: String, direction: CallDirection, line: Line, from: String, to: String, state: CallState,
    ): FakeCall {
        val call = FakeCall(
            CallInfo(
                callId = callId,
                direction = direction,
                lineId = line.id,
                from = from,
                to = to,
                startedAt = System.currentTimeMillis(),
            ),
            state,
        )
        calls[callId] = call
        return call
    }

    private fun activeCallLocked(): FakeCall? = calls.values.firstOrNull { it.state != CallState.ENDED }

    private fun callOrThrow(callId: String): FakeCall = calls[callId] ?: throw notFound("call $callId")

    private fun liveCallOrThrow(callId: String): FakeCall =
        callOrThrow(callId).also { if (it.state == CallState.ENDED) throw callGone() }

    private fun peerOrThrow(callId: String): LoopbackRemotePeer = synchronized(lock) {
        val call = liveCallOrThrow(callId)
        call.peer ?: try {
            remotePeerFactory().also { call.peer = it }
        } catch (e: Exception) {
            throw mediaFailed(e)
        }
    }

    private inline fun <T> negotiate(block: () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: BackendException) {
        throw e
    } catch (e: Exception) {
        throw mediaFailed(e)
    }

    // ---- Queue and messaging ------------------------------------------------------------------------

    override suspend fun readQueue(request: QueueRequest): QueuePage {
        delay(LATENCY_MS)
        return queues.read(request)
    }

    override suspend fun confirmQueue(request: ConfirmRequest): ConfirmReply {
        delay(LATENCY_MS)
        return queues.confirm(request)
    }

    override suspend fun adoptQueues(request: AdoptRequest) {
        delay(LATENCY_MS)
        queues.adopt(request.deviceIds)
    }

    override suspend fun downloadFile(number: Long, position: Int): SealedFile {
        delay(LATENCY_MS)
        return queues.file(number, position)
    }

    override suspend fun markRead(request: ReadRequest): Receipt {
        delay(LATENCY_MS)
        return queues.put(QueueItem.Read(request.messageIds), asReply = true)
    }

    override suspend fun sendMessage(messageId: String, request: SendMessageRequest, files: List<MessageFile>): Receipt {
        delay(LATENCY_MS)
        return synchronized(lock) {
            val known = messages[messageId]
            if (known != null && request.attempt <= known.attempt) return@synchronized queues.receiptFor(messageId)
            val contents = files.map { it.file.readBytes() }
            val message = Message(
                id = messageId,
                lineId = lineOrThrow(request.lineId).id,
                direction = MessageDirection.OUTBOUND,
                from = lineOrThrow(request.lineId).number,
                participants = request.to,
                text = request.text,
                media = files.map { MediaRef(it.contentType, it.fileName) },
                status = MessageStatus.SENT,
                sentAt = System.currentTimeMillis(),
                attempt = request.attempt,
            )
            messages[messageId] = message
            scope.launch { deliver(message) }
            queues.put(QueueItem.NewMessage(message), contents, asReply = true)
        }
    }

    /** An inbound message arrives and is pushed. */
    private fun simulateIncomingMessage(lineId: String, participants: List<String>, text: String) {
        val message = Message(
            id = newId(),
            lineId = lineId,
            direction = MessageDirection.INBOUND,
            from = participants.first(),
            participants = participants,
            text = text,
            status = MessageStatus.RECEIVED,
            sentAt = System.currentTimeMillis(),
            attempt = 1,
        )
        queues.put(QueueItem.NewMessage(message))
    }

    private suspend fun deliver(message: Message) {
        delay(DELIVERY_MS)
        val failed = NUMBER_UNDELIVERABLE in message.participants
        val status = if (failed) MessageStatus.FAILED else MessageStatus.DELIVERED
        queues.put(QueueItem.NewStatus(message.id, message.attempt, status))
        if (failed) return
        delay(AUTO_REPLY_MS)
        val reply = message.text?.takeIf { it.isNotEmpty() }?.let { "You said: \"$it\"" } ?: "Got your attachment!"
        simulateIncomingMessage(message.lineId, message.participants, reply)
    }

    // ---- Shared helpers -----------------------------------------------------------------------

    private fun newId() = UUID.randomUUID().toString()

    private fun lineOrThrow(lineId: String): Line = LINES.firstOrNull { it.id == lineId } ?: throw notFound("line $lineId")

    private fun notFound(what: String) = BackendException(404, "not_found", "unknown $what")

    private fun invalid(message: String) = BackendException(400, "invalid_request", message)

    private fun callGone() = BackendException(409, BackendException.CALL_GONE, "the call is no longer available")

    private fun mediaFailed(cause: Exception) =
        BackendException(502, "media_failed", cause.message ?: "media negotiation failed", cause)

    companion object {
        val LINES = listOf(
            Line("line-1", "+12025550100", "US", "Personal"),
            Line("line-2", "+12025550199", "US", "Work"),
        )

        /** Dial it and, 5 s after you hang up, it calls you back. */
        const val NUMBER_CALLS_BACK = "+12025550101"
        /** Always busy. */
        const val NUMBER_BUSY = "+12025550102"
        /** Rings out: `timeout` after the ring window. */
        const val NUMBER_NO_ANSWER = "+12025550103"
        /** Messages to it end `failed`. */
        const val NUMBER_UNDELIVERABLE = "+12025550104"

        /** Simulated round trip of each request. */
        private const val LATENCY_MS = 120L
        private const val ANSWER_MS = 3_000L
        private const val BUSY_MS = 1_500L

        /** Ring window of inbound calls and of outbound calls nobody answers. */
        private const val RING_MS = 30_000L
        private const val CONNECT_MS = 400L
        private const val CALL_BACK_MS = 5_000L
        private const val DELIVERY_MS = 2_000L
        private const val AUTO_REPLY_MS = 3_000L
    }
}
