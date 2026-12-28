package codes.thisguy.apps.flarephone.backend

import codes.thisguy.apps.flarephone.data.PhoneNumbers
import java.util.Base64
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
 * The far side of a fake call's media: stands in for the SFU. The app's mock flavor backs it
 * with `media.LoopbackRemotePeer`; tests pass a stub.
 */
interface RemotePeer {
    suspend fun answerPublishOffer(sdpOffer: String): String
    suspend fun createSubscribeOffer(): String
    suspend fun setSubscribeAnswer(sdpAnswer: String)
    fun close()
}

/** Every delay the fake uses, so tests can reason in virtual time. */
data class FakeTimings(
    /** Simulated round trip of each request. */
    val latencyMs: Long = 0,
    /** Outbound: how long the far end takes to pick up. */
    val answerDelayMs: Long = 3_000,
    val busyDelayMs: Long = 1_500,
    /** Ring window of inbound calls and of outbound calls nobody answers. */
    val ringTimeoutMs: Long = 30_000,
    /** Inbound: `connecting` -> `connected` after the answer request. */
    val connectDelayMs: Long = 400,
    val callBackDelayMs: Long = 5_000,
    val messageSentDelayMs: Long = 700,
    val messageDeliveredDelayMs: Long = 1_300,
    val autoReplyDelayMs: Long = 3_000,
)

/**
 * In-memory backend for the mock flavor: one account with two lines, seeded history, scripted
 * calls and message delivery. All waiting happens with [delay] on [scope] and all timestamps come
 * from [clock], so a test scheduler makes it fully deterministic.
 *
 * Numbers with scripted behaviour when dialled: [NUMBER_CALLS_BACK], [NUMBER_BUSY],
 * [NUMBER_NO_ANSWER]; when texted: [NUMBER_UNDELIVERABLE].
 */
class FakeBackendApi(
    private val scope: CoroutineScope,
    private val remotePeerFactory: () -> RemotePeer,
    private val clock: () -> Long = System::currentTimeMillis,
    private val timings: FakeTimings = FakeTimings(),
) : BackendApi, PushSource, IncomingCallSimulator {

    private data class Live(val info: CallInfo, val offer: CallEvent.MediaOffer? = null) {
        val state get() = CallEvent.State(info.state, info.endReason)
    }

    /** [seq] is the number of the last change in the feed; 0 until there is one. */
    private class FakeCall(info: CallInfo) {
        /** The current state and the offer nobody has answered yet: what a new event stream starts with. */
        val live = MutableStateFlow(Live(info))
        var info: CallInfo
            get() = live.value.info
            set(value) {
                live.value = live.value.copy(info = value)
            }
        var seq = 0L
        var peer: RemotePeer? = null
        var subscribeAnswer: String? = null
        var script: Job? = null
        val dtmf = StringBuilder()
    }

    private class FakeMessage(var dto: Message, var seq: Long)

    private class FakeConversation(var dto: Conversation, var seq: Long)

    private class StoredMedia(val ref: MediaRef, val bytes: ByteArray)

    private val lock = Any()

    /** Cursors of an earlier process are expired: its data is gone. */
    private val epoch = clock()
    private var lastSeq = 0L
    private val lines = listOf(
        Line("line-1", "+12025550100", "US", "Personal", LineCapabilities(voice = true, sms = true, mms = true)),
        Line("line-2", "+12025550199", "US", "Work", LineCapabilities(voice = true, sms = true, mms = true)),
    )
    private val account = Account("user-1", "Sam Mock", lines)
    private val contacts = mapOf(
        "+12025550123" to "Alex Rivera",
        "+12025550142" to "Jordan Lee",
        NUMBER_CALLS_BACK to "Callback Test",
    )

    private val calls = LinkedHashMap<String, FakeCall>()

    /** Hung up before they were placed. */
    private val hungUpIds = HashSet<String>()
    private val conversations = LinkedHashMap<String, FakeConversation>()
    private val messages = LinkedHashMap<String, FakeMessage>()
    private val deletedMessages = HashMap<String, Long>()

    /** Replaced before they arrived. */
    private val replacedIds = HashSet<String>()
    private val media = HashMap<String, StoredMedia>()
    private val devices = HashMap<String, DeviceRegistration>()

    private val _pushes = MutableSharedFlow<PushPayload>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** What FCM would deliver; route it through the same handler as real pushes. */
    override val pushes: SharedFlow<PushPayload> = _pushes.asSharedFlow()

    init {
        seed()
    }

    // ---- Auth / account -----------------------------------------------------------------------

    override suspend fun login(request: LoginRequest): LoginResponse {
        latency()
        return LoginResponse("mock-token-${UUID.randomUUID()}")
    }

    override suspend fun logout() {
        latency()
        synchronized(lock) { devices.clear() }
    }

    override suspend fun getAccount(): Account {
        latency()
        return account
    }

    override suspend fun registerDevice(installationId: String, registration: DeviceRegistration) {
        latency()
        synchronized(lock) { devices[installationId] = registration }
    }

    /** The loopback peer lives in this process: host candidates are enough. */
    override suspend fun getIceServers(): IceServersResponse {
        latency()
        return IceServersResponse(emptyList(), ttlSeconds = 3_600)
    }

    // ---- Calls --------------------------------------------------------------------------------

    override suspend fun placeCall(callId: String, request: PlaceCallRequest): CallInfo {
        latency()
        return synchronized(lock) {
            calls[callId]?.let { return@synchronized it.info }
            if (callId in hungUpIds) throw callGone()
            val line = lineOrThrow(request.lineId)
            if (!line.capabilities.voice) throw invalid("line cannot place calls")
            if (request.to.isBlank()) throw invalid("missing destination")
            if (activeCallLocked() != null) throw BackendException(409, BackendException.LINE_BUSY, "another call is in progress")
            val call = newCallLocked(callId, CallDirection.OUTBOUND, line, from = line.number, to = request.to, CallState.DIALING)
            call.script = scope.launch {
                when (request.to) {
                    NUMBER_BUSY -> {
                        delay(timings.busyDelayMs)
                        end(call, CallEndReason.BUSY)
                    }
                    NUMBER_NO_ANSWER -> {
                        delay(timings.ringTimeoutMs)
                        end(call, CallEndReason.TIMEOUT)
                    }
                    else -> {
                        delay(timings.answerDelayMs)
                        connect(call)
                    }
                }
            }
            call.info
        }
    }

    override suspend fun getCall(callId: String): CallInfo {
        latency()
        return synchronized(lock) { callOrThrow(callId).info }
    }

    override suspend fun offerMedia(callId: String, request: MediaOfferRequest): MediaAnswerResponse {
        latency()
        val peer = peerOrThrow(callId)
        val answer = negotiate { peer.answerPublishOffer(request.sdpOffer) }
        return MediaAnswerResponse(request.session, answer)
    }

    override suspend fun renegotiateMedia(callId: String, request: RenegotiateRequest) {
        latency()
        val call = synchronized(lock) { liveCallOrThrow(callId) }
        if (call.subscribeAnswer == request.sdpAnswer) return
        val peer = peerOrThrow(callId)
        negotiate { peer.setSubscribeAnswer(request.sdpAnswer) }
        synchronized(lock) {
            call.subscribeAnswer = request.sdpAnswer
            call.live.value = call.live.value.copy(offer = null)
        }
    }

    override suspend fun answerCall(callId: String): CallInfo {
        latency()
        return synchronized(lock) {
            val call = callOrThrow(callId)
            if (call.info.direction != CallDirection.INBOUND || call.info.state == CallState.ENDED) throw callGone()
            if (call.info.state != CallState.RINGING) return@synchronized call.info
            call.info = call.info.copy(state = CallState.CONNECTING)
            call.script?.cancel() // the ring timeout
            call.script = scope.launch {
                delay(timings.connectDelayMs)
                connect(call)
            }
            call.info
        }
    }

    override suspend fun declineCall(callId: String, request: DeclineRequest) {
        latency()
        val call = synchronized(lock) { callOrThrow(callId) }
        end(
            call,
            when (request.reason) {
                DeclineReason.DECLINED -> CallEndReason.DECLINED
                DeclineReason.BUSY -> CallEndReason.BUSY
                DeclineReason.FAILED -> CallEndReason.FAILED
            },
        )
    }

    override suspend fun hangupCall(callId: String) {
        latency()
        val call = synchronized(lock) { calls[callId].also { if (it == null) hungUpIds += callId } } ?: return
        val info = call.info
        // An inbound call that is still pending cannot be terminated, only rejected.
        val pending = info.direction == CallDirection.INBOUND && info.state == CallState.RINGING
        val reason = if (pending) CallEndReason.DECLINED else CallEndReason.LOCAL_HANGUP
        if (end(call, reason) && info.direction == CallDirection.OUTBOUND && info.to == NUMBER_CALLS_BACK) {
            scope.launch {
                delay(timings.callBackDelayMs)
                simulateIncomingCall(NUMBER_CALLS_BACK)
            }
        }
    }

    override suspend fun sendDtmf(callId: String, request: DtmfRequest) {
        latency()
        synchronized(lock) { liveCallOrThrow(callId).dtmf.append(request.digits) }
    }

    override fun callEvents(callId: String): Flow<CallEvent> = flow {
        val call = synchronized(lock) { callOrThrow(callId) }
        var last: Live? = null
        emitAll(
            call.live.transformWhile { now ->
                if (now.state != last?.state) emit(now.state)
                if (now.offer != null && now.offer != last?.offer) emit(now.offer)
                last = now
                now.info.state != CallState.ENDED
            },
        )
    }

    /**
     * Rings the first line from [from]. Emits [PushPayload.IncomingCall] (answerable for
     * [FakeTimings.ringTimeoutMs]) and ends the call with `timeout` if nobody answers. While
     * another call is up, the caller gets busy and only a missed call is recorded.
     */
    override fun simulateIncomingCall(from: String): String {
        val line = lines.first()
        return synchronized(lock) {
            if (activeCallLocked() != null) {
                val missed = newCallLocked(newId(), CallDirection.INBOUND, line, from, line.number, CallState.ENDED)
                missed.info = missed.info.copy(endReason = CallEndReason.BUSY, endedAt = missed.info.startedAt)
                missed.seq = ++lastSeq
                return@synchronized missed.info.callId
            }
            val call = newCallLocked(newId(), CallDirection.INBOUND, line, from, line.number, CallState.RINGING)
            val info = call.info
            _pushes.tryEmit(
                PushPayload.IncomingCall(
                    info.callId, account.userId, info.lineId, info.from, info.displayName,
                    ttlMs = timings.ringTimeoutMs,
                ),
            )
            call.script = scope.launch {
                delay(timings.ringTimeoutMs)
                end(call, CallEndReason.TIMEOUT)
            }
            info.callId
        }
    }

    /** The remote caller gives up on a ringing inbound call. */
    fun simulateCallerCancel(callId: String) {
        val call = synchronized(lock) { calls[callId] } ?: return
        if (call.info.state == CallState.RINGING) end(call, CallEndReason.CALLER_CANCELLED)
    }

    fun dtmfDigits(callId: String): String = synchronized(lock) { calls[callId]?.dtmf?.toString().orEmpty() }

    fun registeredDevice(installationId: String): DeviceRegistration? = synchronized(lock) { devices[installationId] }

    private suspend fun connect(call: FakeCall) {
        val connected = synchronized(lock) {
            if (call.info.state == CallState.ENDED) return@synchronized false
            call.info = call.info.copy(state = CallState.CONNECTED, answeredAt = clock())
            true
        }
        if (!connected) return
        try {
            val offer = peerOrThrow(call.info.callId).createSubscribeOffer()
            synchronized(lock) { call.live.value = call.live.value.copy(offer = CallEvent.MediaOffer(SUBSCRIBE_SESSION, offer)) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            end(call, CallEndReason.FAILED)
        }
    }

    /** Returns false if the call had already ended. Never suspends: scripts call it last. */
    private fun end(call: FakeCall, reason: CallEndReason): Boolean {
        val peer = synchronized(lock) {
            val before = call.info
            if (before.state == CallState.ENDED) return false
            call.live.value = Live(before.copy(state = CallState.ENDED, endReason = reason, endedAt = clock()))
            call.seq = ++lastSeq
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
        val remote = if (direction == CallDirection.INBOUND) from else to
        val call = FakeCall(
            CallInfo(
                callId = callId,
                direction = direction,
                lineId = line.id,
                from = from,
                to = to,
                displayName = contacts[remote],
                state = state,
                startedAt = clock(),
            ),
        )
        calls[callId] = call
        return call
    }

    private fun activeCallLocked(): FakeCall? = calls.values.firstOrNull { it.info.state != CallState.ENDED }

    private fun callOrThrow(callId: String): FakeCall = calls[callId] ?: throw notFound("call $callId")

    private fun liveCallOrThrow(callId: String): FakeCall =
        callOrThrow(callId).also { if (it.info.state == CallState.ENDED) throw callGone() }

    private fun peerOrThrow(callId: String): RemotePeer = synchronized(lock) {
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
        latency()
        val after = when {
            since == null -> 0L
            since.startsWith("$epoch:") -> since.substringAfter(':').toLong()
            else -> throw BackendException(410, BackendException.CURSOR_EXPIRED, "unknown cursor")
        }
        return synchronized(lock) {
            val changed = messages.values.map { it.seq } + conversations.values.map { it.seq } +
                calls.values.map { it.seq } + deletedMessages.values
            val waiting = changed.filter { it > after }.sorted()
            val last = waiting.take(PAGE_SIZE).lastOrNull() ?: after
            val inPage = after + 1..last
            val pageMessages = messages.values.filter { it.seq in inPage }.map { it.dto }
            val withMessages = pageMessages.map { it.conversationId }.toSet()
            ChangesPage(
                messages = pageMessages,
                conversations = conversations.values.filter { it.seq in inPage || it.dto.id in withMessages }.map { it.dto },
                calls = calls.values.filter { it.seq in inPage }.map { it.info },
                deletedMessageIds = deletedMessages.filterValues { it in inPage }.keys.toList(),
                cursor = "$epoch:$last",
                hasMore = waiting.size > PAGE_SIZE,
            )
        }
    }

    override suspend fun sendMessage(messageId: String, request: SendMessageRequest) {
        latency()
        synchronized(lock) {
            if (messageId in messages) return
            if (messageId in replacedIds || messageId in deletedMessages) {
                throw BackendException(409, "replaced", "the message was replaced")
            }
            val line = lineOrThrow(request.lineId)
            val recipients = request.to.distinct()
            if (recipients.isEmpty()) throw invalid("no recipients")
            if (request.text.isNullOrEmpty() && request.mediaIds.isEmpty()) throw invalid("empty message")
            if (!line.capabilities.sms) throw invalid("line cannot send messages")
            val refs = request.mediaIds.map { media[it]?.ref ?: throw notFound("media $it") }
            request.replaces?.let(::replaceLocked)
            val message = Message(
                id = messageId,
                conversationId = conversationLocked(line.id, recipients).dto.id,
                direction = MessageDirection.OUTBOUND,
                from = line.number,
                to = recipients,
                text = request.text,
                media = refs,
                status = MessageStatus.QUEUED,
                sentAt = clock(),
            )
            messages[messageId] = FakeMessage(message, ++lastSeq)
            scope.launch { deliver(message) }
        }
    }

    private fun replaceLocked(messageId: String) {
        when (messages[messageId]?.dto?.status) {
            null -> replacedIds += messageId
            MessageStatus.FAILED -> {
                messages.remove(messageId)
                deletedMessages[messageId] = ++lastSeq
            }
            else -> throw BackendException(409, BackendException.ALREADY_SENT, "the message was sent")
        }
    }

    override suspend fun markRead(messageId: String) {
        latency()
        synchronized(lock) {
            val read = messages[messageId]?.dto ?: throw notFound("message $messageId")
            val unread = messages.values.map { it.dto }.filter { it.conversationId == read.conversationId }
                .dropWhile { it.id != messageId }.drop(1)
                .count { it.direction == MessageDirection.INBOUND }
            setUnreadLocked(conversations.getValue(read.conversationId), unread)
        }
    }

    override suspend fun uploadMedia(bytes: ByteArray, contentType: String, fileName: String?): MediaRef {
        latency()
        return synchronized(lock) { storeMediaLocked(bytes, contentType, fileName) }
    }

    override suspend fun downloadMedia(mediaId: String): ByteArray {
        latency()
        return synchronized(lock) { media[mediaId]?.bytes?.copyOf() ?: throw notFound("media $mediaId") }
    }

    /** An inbound message arrives on [lineId] and is announced with [PushPayload.Message]. */
    fun simulateIncomingMessage(from: String, text: String, lineId: String = lines.first().id): Message =
        synchronized(lock) {
            val line = lineOrThrow(lineId)
            val conversation = conversationLocked(line.id, listOf(from))
            val message = Message(
                id = newId(),
                conversationId = conversation.dto.id,
                direction = MessageDirection.INBOUND,
                from = from,
                to = listOf(line.number),
                text = text,
                status = MessageStatus.RECEIVED,
                sentAt = clock(),
            )
            messages[message.id] = FakeMessage(message, ++lastSeq)
            setUnreadLocked(conversation, conversation.dto.unreadCount + 1)
            _pushes.tryEmit(PushPayload.Message(message.id))
            message
        }

    private suspend fun deliver(message: Message) {
        delay(timings.messageSentDelayMs)
        if (NUMBER_UNDELIVERABLE in message.to) {
            setStatus(message.id, MessageStatus.FAILED, errorCode = "undeliverable")
            return
        }
        setStatus(message.id, MessageStatus.SENT)
        delay(timings.messageDeliveredDelayMs)
        setStatus(message.id, MessageStatus.DELIVERED)
        delay(timings.autoReplyDelayMs)
        val reply = message.text?.takeIf { it.isNotEmpty() }?.let { "You said: \"$it\"" } ?: "Got your attachment!"
        simulateIncomingMessage(message.to.first(), reply, lineIdOf(message.from))
    }

    private fun setStatus(messageId: String, status: MessageStatus, errorCode: String? = null) {
        synchronized(lock) {
            val message = messages[messageId] ?: return
            message.dto = message.dto.copy(status = status, errorCode = errorCode)
            message.seq = ++lastSeq
            _pushes.tryEmit(PushPayload.Message(messageId))
        }
    }

    private fun setUnreadLocked(conversation: FakeConversation, unread: Int) {
        conversation.dto = conversation.dto.copy(unreadCount = unread)
        conversation.seq = ++lastSeq
    }

    private fun lineIdOf(number: String): String = lines.first { it.number == number }.id

    private fun conversationLocked(lineId: String, participants: List<String>): FakeConversation {
        val id = PhoneNumbers.conversationKey(lineId, participants)
        return conversations.getOrPut(id) { FakeConversation(Conversation(id, lineId, participants.sorted()), ++lastSeq) }
    }

    private fun storeMediaLocked(bytes: ByteArray, contentType: String, fileName: String?): MediaRef {
        val ref = MediaRef(newId(), contentType, bytes.size.toLong(), fileName)
        media[ref.id] = StoredMedia(ref, bytes.copyOf())
        return ref
    }

    // ---- Shared helpers -----------------------------------------------------------------------

    private suspend fun latency() {
        if (timings.latencyMs > 0) delay(timings.latencyMs)
    }

    private fun newId() = UUID.randomUUID().toString()

    private fun lineOrThrow(lineId: String): Line = lines.firstOrNull { it.id == lineId } ?: throw notFound("line $lineId")

    private fun notFound(what: String) = BackendException(404, "not_found", "unknown $what")

    private fun invalid(message: String) = BackendException(400, "invalid_request", message)

    private fun callGone() = BackendException(409, BackendException.CALL_GONE, "the call is no longer available")

    private fun mediaFailed(cause: Exception) =
        BackendException(502, "media_failed", cause.message ?: "media negotiation failed", cause)

    // ---- Seed data ----------------------------------------------------------------------------

    private fun seed() {
        val now = clock()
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
                displayName = contacts[remote],
                state = CallState.ENDED,
                endReason = reason,
                startedAt = started,
                answeredAt = talkMs?.let { started + 6_000 },
                endedAt = started + 6_000 + (talkMs ?: 20_000),
            )
            calls[info.callId] = FakeCall(info).also { it.seq = ++lastSeq }
        }
        call(CallDirection.INBOUND, personal, "+12025550123", 2 * HOUR, 5 * MINUTE, CallEndReason.REMOTE_HANGUP)
        call(CallDirection.OUTBOUND, personal, "+12025550142", 5 * HOUR, 90_000, CallEndReason.LOCAL_HANGUP)
        call(CallDirection.INBOUND, personal, "+12025550167", 26 * HOUR, null, CallEndReason.TIMEOUT)
        call(CallDirection.OUTBOUND, work, "+12025550188", 30 * HOUR, null, CallEndReason.BUSY)
        call(CallDirection.INBOUND, work, "+12025550188", 49 * HOUR, 12 * MINUTE, CallEndReason.LOCAL_HANGUP)

        class Seed(val inbound: Boolean, val agoMs: Long, val text: String, val media: MediaRef? = null)

        fun conversation(line: Line, remote: String, unread: Int, vararg entries: Seed) {
            val conversation = conversationLocked(line.id, listOf(remote))
            for (entry in entries) {
                val message = Message(
                    id = "seed-message-${++seeded}",
                    conversationId = conversation.dto.id,
                    direction = if (entry.inbound) MessageDirection.INBOUND else MessageDirection.OUTBOUND,
                    from = if (entry.inbound) remote else line.number,
                    to = listOf(if (entry.inbound) line.number else remote),
                    text = entry.text,
                    media = listOfNotNull(entry.media),
                    status = if (entry.inbound) MessageStatus.RECEIVED else MessageStatus.DELIVERED,
                    sentAt = now - entry.agoMs,
                )
                messages[message.id] = FakeMessage(message, ++lastSeq)
            }
            setUnreadLocked(conversation, unread)
        }

        val photo = storeMediaLocked(Base64.getDecoder().decode(SEED_PNG_BASE64), "image/png", "sunset.png")
        conversation(
            personal, "+12025550123", 1,
            Seed(true, 3 * HOUR, "Are we still on for lunch tomorrow?"),
            Seed(false, 3 * HOUR - MINUTE, "Yes! 12:30 at the usual place?"),
            Seed(true, 2 * HOUR + 10 * MINUTE, "Perfect. I'll call you when I'm outside."),
            Seed(true, 40 * MINUTE, "Running five minutes late, sorry!"),
        )
        conversation(
            personal, "+12025550142", 0,
            Seed(false, 27 * HOUR, "How was the trip?"),
            Seed(true, 26 * HOUR, "Look at this view", photo),
            Seed(false, 26 * HOUR - 2 * MINUTE, "Wow. Jealous."),
        )
        conversation(
            work, "+12025550188", 0,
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

        /** Session on which the fake offers the far end's audio. */
        const val SUBSCRIBE_SESSION = "subscribe"

        private const val PAGE_SIZE = 200
        private const val MINUTE = 60_000L
        private const val HOUR = 60 * MINUTE

        // 1x1 PNG.
        private const val SEED_PNG_BASE64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
    }
}
