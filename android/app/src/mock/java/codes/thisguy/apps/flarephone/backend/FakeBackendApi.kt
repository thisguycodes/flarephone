package codes.thisguy.apps.flarephone.backend

import codes.thisguy.apps.flarephone.media.LoopbackRemotePeer
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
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
 * In-memory backend for the mock flavor: one account with two lines, seeded history, scripted
 * calls and message delivery.
 *
 * Numbers with scripted behaviour when dialled: [NUMBER_CALLS_BACK], [NUMBER_BUSY],
 * [NUMBER_NO_ANSWER]; when texted: [NUMBER_UNDELIVERABLE].
 */
class FakeBackendApi(
    private val scope: CoroutineScope,
    /** The far side of a call's media: stands in for the SFU. */
    private val remotePeerFactory: () -> LoopbackRemotePeer,
) : BackendApi, PushSource {

    /** What a new event stream starts with: the current state, and the offer nobody has answered yet. */
    private data class Live(val state: CallEvent.State, val offer: CallEvent.MediaOffer? = null)

    /** [seq] is the number of the last change in the feed; 0 until there is one. */
    private class FakeCall(var info: CallInfo, state: CallState) {
        val live = MutableStateFlow(Live(CallEvent.State(state, info.endReason)))
        val state: CallState get() = live.value.state.state
        var seq = 0L
        var peer: LoopbackRemotePeer? = null
        /** The answers given and received, for repeated requests. */
        var publishAnswer: SdpAnswer? = null
        var subscribeAnswer: SdpAnswer? = null
        var script: Job? = null

        fun enter(state: CallState) {
            live.value = live.value.copy(state = CallEvent.State(state))
        }
    }

    private class FakeMessage(val dto: Message, val seq: Long)

    private val lock = Any()

    /** Starts at the clock, so that the cursor of an earlier process still works: this one's data is newer. */
    private var lastSeq = System.currentTimeMillis()
    private val lines = listOf(
        Line("line-1", "+12025550100", "US", "Personal"),
        Line("line-2", "+12025550199", "US", "Work"),
    )
    private val account = Account("Sam Mock", "sam@example.com", lines)

    private val calls = LinkedHashMap<String, FakeCall>()

    /** Hung up before they were placed. */
    private val hungUpIds = HashSet<String>()
    private val messages = LinkedHashMap<String, FakeMessage>()

    /** Addresses by media id. */
    private val media = HashMap<String, String>()

    private val _pushes = MutableSharedFlow<String>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** What FCM would deliver; route it through the same handler as real pushes. */
    override val pushes: SharedFlow<String> = _pushes.asSharedFlow()

    init {
        seed()
    }

    // ---- Auth / account -----------------------------------------------------------------------

    override suspend fun login(request: LoginRequest): LoginResponse {
        delay(LATENCY_MS)
        return LoginResponse("mock-token-${UUID.randomUUID()}", PUSH_KEY)
    }

    override suspend fun logout() = delay(LATENCY_MS)

    override suspend fun getAccount(): Account {
        delay(LATENCY_MS)
        return account
    }

    override suspend fun registerDevice(installationId: String) = Unit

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
     * Rings the first line from [from]. Pushes [PushPayload.IncomingCall] and ends the call with
     * `timeout` after [RING_MS] if nobody answers. While another call is up, the caller gets busy and
     * the app learns of the missed call only from the change feed.
     */
    fun simulateIncomingCall(from: String = "+12025550123"): String {
        val line = lines.first()
        return synchronized(lock) {
            if (activeCallLocked() != null) {
                val missed = newCallLocked(newId(), CallDirection.INBOUND, line, from, line.number, CallState.ENDED)
                missed.info = missed.info.copy(endReason = CallEndReason.BUSY, endedAt = missed.info.startedAt)
                missed.seq = ++lastSeq
                push(PushPayload.Changes)
                return@synchronized missed.info.callId
            }
            val call = newCallLocked(newId(), CallDirection.INBOUND, line, from, line.number, CallState.RINGING)
            val info = call.info
            push(PushPayload.IncomingCall(info.callId, info.lineId, info.from))
            call.script = scope.launch {
                delay(RING_MS)
                end(call, CallEndReason.TIMEOUT)
            }
            info.callId
        }
    }

    private fun push(payload: PushPayload) {
        val cipher = Cipher.getInstance(PushPayload.CIPHER)
        // Without parameters the cipher makes a random nonce of 12 bytes and a tag of 128 bits.
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(Base64.getDecoder().decode(PUSH_KEY), "AES"))
        val encrypted = cipher.doFinal(BackendJson.encodeToString(payload).encodeToByteArray())
        _pushes.tryEmit(Base64.getEncoder().encodeToString(cipher.iv + encrypted))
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
            call.seq = ++lastSeq
            push(PushPayload.Changes)
            call.script?.cancel()
            call.script = null
            call.peer.also { call.peer = null }
        }
        peer?.close()
        return true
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

    // ---- Change feed and messaging --------------------------------------------------------------

    override suspend fun getChanges(since: String?): ChangesPage {
        delay(LATENCY_MS)
        val after = since?.toLong() ?: 0
        return synchronized(lock) {
            ChangesPage(
                messages = messages.values.filter { it.seq > after }.map { it.dto },
                calls = calls.values.filter { it.seq > after }.map { it.info },
                cursor = "$lastSeq",
                hasMore = false,
            )
        }
    }

    override suspend fun sendMessage(messageId: String, request: SendMessageRequest, files: List<MessageFile>) {
        delay(LATENCY_MS)
        synchronized(lock) {
            val known = messages[messageId]?.dto
            if (known != null && known.status != MessageStatus.FAILED) return
            val message = known?.copy(status = MessageStatus.SENT, sentAt = System.currentTimeMillis()) ?: Message(
                id = messageId,
                lineId = lineOrThrow(request.lineId).id,
                direction = MessageDirection.OUTBOUND,
                from = lineOrThrow(request.lineId).number,
                participants = request.to,
                text = request.text,
                media = files.map { storeMediaLocked(it.file.readBytes(), it.contentType, it.fileName) },
                status = MessageStatus.SENT,
                sentAt = System.currentTimeMillis(),
            )
            storeLocked(message)
            scope.launch { deliver(message) }
        }
    }

    override fun mediaUrl(mediaId: String): String = synchronized(lock) { media[mediaId].orEmpty() }

    /** An inbound message arrives and is announced with [PushPayload.Changes]. */
    private fun simulateIncomingMessage(lineId: String, participants: List<String>, text: String) = synchronized(lock) {
        storeLocked(
            Message(
                id = newId(),
                lineId = lineId,
                direction = MessageDirection.INBOUND,
                from = participants.first(),
                participants = participants,
                text = text,
                status = MessageStatus.RECEIVED,
                sentAt = System.currentTimeMillis(),
            ),
        )
    }

    private suspend fun deliver(message: Message) {
        delay(DELIVERY_MS)
        val failed = NUMBER_UNDELIVERABLE in message.participants
        synchronized(lock) {
            storeLocked(message.copy(status = if (failed) MessageStatus.FAILED else MessageStatus.DELIVERED))
        }
        if (failed) return
        delay(AUTO_REPLY_MS)
        val reply = message.text?.takeIf { it.isNotEmpty() }?.let { "You said: \"$it\"" } ?: "Got your attachment!"
        simulateIncomingMessage(message.lineId, message.participants, reply)
    }

    private fun storeLocked(message: Message) {
        messages[message.id] = FakeMessage(message, ++lastSeq)
        push(PushPayload.Changes)
    }

    /** The picture is its own address, so that Coil can show it without a server. */
    private fun storeMediaLocked(bytes: ByteArray, contentType: String, fileName: String?): MediaRef {
        val ref = MediaRef(newId(), contentType, fileName)
        media[ref.id] = "data:$contentType;base64,${Base64.getEncoder().encodeToString(bytes)}"
        return ref
    }

    // ---- Shared helpers -----------------------------------------------------------------------

    private fun newId() = UUID.randomUUID().toString()

    private fun lineOrThrow(lineId: String): Line = lines.firstOrNull { it.id == lineId } ?: throw notFound("line $lineId")

    private fun notFound(what: String) = BackendException(404, "not_found", "unknown $what")

    private fun invalid(message: String) = BackendException(400, "invalid_request", message)

    private fun callGone() = BackendException(409, BackendException.CALL_GONE, "the call is no longer available")

    private fun mediaFailed(cause: Exception) =
        BackendException(502, "media_failed", cause.message ?: "media negotiation failed", cause)

    // ---- Seed data ----------------------------------------------------------------------------

    private fun seed() {
        val now = System.currentTimeMillis()
        val personal = lines[0]
        val work = lines[1]

        // The same ids in every process, so that the history is not doubled when the app starts again.
        var seeded = 0

        fun call(
            direction: CallDirection,
            line: Line,
            remote: String,
            startedAgoMs: Long,
            talkMs: Long?,
            reason: CallEndReason,
        ) {
            val started = now - startedAgoMs
            val info = CallInfo(
                callId = "seed-call-${++seeded}",
                direction = direction,
                lineId = line.id,
                from = if (direction == CallDirection.INBOUND) remote else line.number,
                to = if (direction == CallDirection.INBOUND) line.number else remote,
                endReason = reason,
                startedAt = started,
                answeredAt = talkMs?.let { started + 6_000 },
                endedAt = started + 6_000 + (talkMs ?: 20_000),
            )
            calls[info.callId] = FakeCall(info, CallState.ENDED).also { it.seq = ++lastSeq }
        }
        call(CallDirection.INBOUND, personal, "+12025550123", 2 * HOUR, 5 * MINUTE, CallEndReason.REMOTE_HANGUP)
        call(CallDirection.OUTBOUND, personal, "+12025550142", 5 * HOUR, 90_000, CallEndReason.LOCAL_HANGUP)
        call(CallDirection.INBOUND, personal, "+12025550167", 26 * HOUR, null, CallEndReason.TIMEOUT)
        call(CallDirection.OUTBOUND, work, "+12025550188", 30 * HOUR, null, CallEndReason.BUSY)
        call(CallDirection.INBOUND, work, "+12025550188", 49 * HOUR, 12 * MINUTE, CallEndReason.LOCAL_HANGUP)

        class Seed(val inbound: Boolean, val agoMs: Long, val text: String, val media: MediaRef? = null)

        fun conversation(line: Line, remote: String, vararg entries: Seed) {
            for (entry in entries) {
                val message = Message(
                    id = "seed-message-${++seeded}",
                    lineId = line.id,
                    direction = if (entry.inbound) MessageDirection.INBOUND else MessageDirection.OUTBOUND,
                    from = if (entry.inbound) remote else line.number,
                    participants = listOf(remote),
                    text = entry.text,
                    media = listOfNotNull(entry.media),
                    status = if (entry.inbound) MessageStatus.RECEIVED else MessageStatus.DELIVERED,
                    sentAt = now - entry.agoMs,
                )
                messages[message.id] = FakeMessage(message, ++lastSeq)
            }
        }

        val photo = storeMediaLocked(Base64.getDecoder().decode(SEED_PNG_BASE64), "image/png", "sunset.png")
        conversation(
            personal, "+12025550123",
            Seed(true, 3 * HOUR, "Are we still on for lunch tomorrow?"),
            Seed(false, 3 * HOUR - MINUTE, "Yes! 12:30 at the usual place?"),
            Seed(true, 2 * HOUR + 10 * MINUTE, "Perfect. I'll call you when I'm outside."),
            Seed(true, 40 * MINUTE, "Running five minutes late, sorry!"),
        )
        conversation(
            personal, "+12025550142",
            Seed(false, 27 * HOUR, "How was the trip?"),
            Seed(true, 26 * HOUR, "Look at this view", photo),
            Seed(false, 26 * HOUR - 2 * MINUTE, "Wow. Jealous."),
        )
        conversation(
            work, "+12025550188",
            Seed(true, 50 * HOUR, "Can you send over the Q4 numbers?"),
            Seed(false, 49 * HOUR, "Sent. Let me know if anything looks off."),
        )
    }

    companion object {
        /** Dial it and, 5 s after you hang up, it calls you back. */
        const val NUMBER_CALLS_BACK = "+12025550101"
        /** Always busy. */
        const val NUMBER_BUSY = "+12025550102"
        /** Rings out: `timeout` after the ring window. */
        const val NUMBER_NO_ANSWER = "+12025550103"
        /** Messages to it end `failed`. */
        const val NUMBER_UNDELIVERABLE = "+12025550104"

        /** Not a secret, unlike a real one: the same for every sign-in, so that it survives a restart of the app. */
        const val PUSH_KEY = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="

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
        private const val MINUTE = 60_000L
        private const val HOUR = 60 * MINUTE

        // 1x1 PNG.
        private const val SEED_PNG_BASE64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
    }
}
