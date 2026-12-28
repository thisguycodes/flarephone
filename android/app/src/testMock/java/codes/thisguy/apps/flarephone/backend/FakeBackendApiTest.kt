package codes.thisguy.apps.flarephone.backend

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FakeBackendApiTest {

    private class StubPeer(private val failSubscribe: Boolean) : RemotePeer {
        val log = mutableListOf<String>()
        var closed = false

        override suspend fun answerPublishOffer(sdpOffer: String): String {
            log += "publish:$sdpOffer"
            return "answer-to-$sdpOffer"
        }

        override suspend fun createSubscribeOffer(): String {
            if (failSubscribe) throw IllegalStateException("no audio device")
            log += "subscribe-offer"
            return "remote-offer"
        }

        override suspend fun setSubscribeAnswer(sdpAnswer: String) {
            log += "subscribe-answer:$sdpAnswer"
        }

        override fun close() {
            closed = true
        }
    }

    private val peers = mutableListOf<StubPeer>()
    private var failSubscribe = false

    private fun TestScope.newFake() = FakeBackendApi(
        scope = backgroundScope,
        remotePeerFactory = { StubPeer(failSubscribe).also { peers += it } },
        clock = { testScheduler.currentTime },
    )

    private fun TestScope.advance(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private fun TestScope.eventsOf(fake: FakeBackendApi, callId: String): List<CallEvent> {
        val events = mutableListOf<CallEvent>()
        backgroundScope.launch { fake.callEvents(callId).toList(events) }
        runCurrent()
        return events
    }

    private fun TestScope.pushesOf(fake: FakeBackendApi): List<PushPayload> {
        val pushes = mutableListOf<PushPayload>()
        backgroundScope.launch { fake.pushes.toList(pushes) }
        runCurrent()
        return pushes
    }

    private suspend fun FakeBackendApi.message(id: String): Message? = getChanges(null).messages.singleOrNull { it.id == id }

    private inline fun expectError(httpStatus: Int, code: String, block: () -> Unit) {
        try {
            block()
        } catch (e: BackendException) {
            assertEquals(code, e.code)
            assertEquals(httpStatus, e.httpStatus)
            return
        }
        fail("expected BackendException($httpStatus, $code)")
    }

    private val outbound = PlaceCallRequest("line-1", "+12025550123")

    // ---- Account ------------------------------------------------------------------------------

    @Test
    fun `any login works and the account has two full lines`() = runTest {
        val fake = newFake()

        val login = LoginRequest("anyone", "anything")
        assertNotEquals(fake.login(login).token, fake.login(login).token)

        val lines = fake.getAccount().lines
        assertEquals(2, lines.size)
        assertTrue(lines.all { it.capabilities == LineCapabilities(voice = true, sms = true, mms = true) })

        fake.registerDevice("installation-1", DeviceRegistration(appVersion = "1"))
        assertEquals("1", fake.registeredDevice("installation-1")?.appVersion)
        fake.logout()
        assertNull(fake.registeredDevice("installation-1"))
    }

    // ---- Outbound calls -----------------------------------------------------------------------

    @Test
    fun `outbound call connects after three seconds and offers remote audio`() = runTest {
        val fake = newFake()

        val call = fake.placeCall("call-1", outbound)
        assertEquals("call-1", call.callId)
        assertEquals(CallState.DIALING, call.state)
        assertEquals(CallDirection.OUTBOUND, call.direction)
        assertEquals(call, fake.placeCall("call-1", outbound))
        val events = eventsOf(fake, call.callId)

        assertEquals("answer-to-mic-offer", fake.offerMedia(call.callId, MediaOfferRequest("publish", "mic-offer")).sdpAnswer)
        advance(2_999)
        assertEquals(CallState.DIALING, fake.getCall(call.callId).state)
        advance(1)

        assertEquals(
            listOf(
                CallEvent.State(CallState.DIALING),
                CallEvent.State(CallState.CONNECTED),
                CallEvent.MediaOffer(FakeBackendApi.SUBSCRIBE_SESSION, "remote-offer"),
            ),
            events,
        )
        assertEquals(3_000L, fake.getCall(call.callId).answeredAt)

        // Repeated until it is answered, then no more; a repeated answer is not passed on.
        assertEquals(listOf(CallEvent.State(CallState.CONNECTED), events.last()), eventsOf(fake, call.callId))
        repeat(2) { fake.renegotiateMedia(call.callId, RenegotiateRequest("subscribe", "my-answer")) }
        assertEquals(listOf<CallEvent>(CallEvent.State(CallState.CONNECTED)), eventsOf(fake, call.callId))
        fake.sendDtmf(call.callId, DtmfRequest("12"))
        fake.sendDtmf(call.callId, DtmfRequest("#"))
        assertEquals("12#", fake.dtmfDigits(call.callId))
        val peer = peers.single()
        assertEquals(listOf("publish:mic-offer", "subscribe-offer", "subscribe-answer:my-answer"), peer.log)

        advance(600_000) // the far end never hangs up
        assertEquals(CallState.CONNECTED, fake.getCall(call.callId).state)

        fake.hangupCall(call.callId)
        runCurrent()
        assertEquals(CallEvent.State(CallState.ENDED, CallEndReason.LOCAL_HANGUP), events.last())
        assertTrue(peer.closed)
        val ended = fake.getCall(call.callId)
        assertEquals(CallEndReason.LOCAL_HANGUP, ended.endReason)
        assertEquals(603_000L, ended.endedAt)
        expectError(409, BackendException.CALL_GONE) { fake.offerMedia(call.callId, MediaOfferRequest("publish", "again")) }
        fake.hangupCall(call.callId) // idempotent
    }

    @Test
    fun `late subscribers get the current state and the flow completes after ended`() = runTest {
        val fake = newFake()
        val call = fake.placeCall("call-1", outbound)
        advance(3_000)
        fake.hangupCall(call.callId)

        assertEquals(
            listOf<CallEvent>(CallEvent.State(CallState.ENDED, CallEndReason.LOCAL_HANGUP)),
            fake.callEvents(call.callId).toList(),
        )
        expectError(404, "not_found") { fake.callEvents("nope").toList() }
    }

    @Test
    fun `call hung up before it was placed is not dialled`() = runTest {
        val fake = newFake()
        fake.hangupCall("call-1")
        expectError(409, BackendException.CALL_GONE) { fake.placeCall("call-1", outbound) }
        assertEquals(CallState.DIALING, fake.placeCall("call-2", outbound).state)
    }

    @Test
    fun `busy number ends busy`() = runTest {
        val fake = newFake()
        val call = fake.placeCall("k", PlaceCallRequest("line-1", FakeBackendApi.NUMBER_BUSY))
        val events = eventsOf(fake, call.callId)

        advance(1_500)

        assertEquals(CallEvent.State(CallState.ENDED, CallEndReason.BUSY), events.last())
        assertNull(fake.getCall(call.callId).answeredAt)
    }

    @Test
    fun `unanswered number times out after thirty seconds`() = runTest {
        val fake = newFake()
        val call = fake.placeCall("k", PlaceCallRequest("line-2", FakeBackendApi.NUMBER_NO_ANSWER))

        advance(29_999)
        assertEquals(CallState.DIALING, fake.getCall(call.callId).state)
        advance(1)

        assertEquals(CallEndReason.TIMEOUT, fake.getCall(call.callId).endReason)
    }

    @Test
    fun `only one call at a time`() = runTest {
        val fake = newFake()
        val pushes = pushesOf(fake)
        val first = fake.placeCall("k1", outbound)

        expectError(409, BackendException.LINE_BUSY) { fake.placeCall("k2", outbound) }
        val missedId = fake.simulateIncomingCall("+12025550167")

        assertTrue(pushes.isEmpty())
        assertEquals(CallEndReason.BUSY, fake.getCall(missedId).endReason)
        fake.hangupCall(first.callId)
        assertEquals(CallState.DIALING, fake.placeCall("k2", outbound).state)
        expectError(404, "not_found") { fake.placeCall("k3", PlaceCallRequest("line-9", "+1")) }
    }

    @Test
    fun `callback number rings back five seconds after hangup`() = runTest {
        val fake = newFake()
        val pushes = pushesOf(fake)
        val call = fake.placeCall("k", PlaceCallRequest("line-1", FakeBackendApi.NUMBER_CALLS_BACK))
        advance(4_000)
        fake.hangupCall(call.callId)

        advance(4_999)
        assertTrue(pushes.isEmpty())
        advance(1)

        val incoming = pushes.single() as PushPayload.IncomingCall
        assertEquals(FakeBackendApi.NUMBER_CALLS_BACK, incoming.from)
        assertEquals(30_000L, incoming.ttlMs)
        assertEquals(CallState.RINGING, fake.getCall(incoming.callId).state)
    }

    @Test
    fun `a failing media peer ends the call as failed`() = runTest {
        failSubscribe = true
        val fake = newFake()
        val call = fake.placeCall("k", outbound)

        advance(3_000)

        assertEquals(CallEndReason.FAILED, fake.getCall(call.callId).endReason)
    }

    @Test
    fun `hangup of an inbound call that still rings rejects it`() = runTest {
        val fake = newFake()
        val callId = fake.simulateIncomingCall()
        runCurrent()

        fake.hangupCall(callId)

        assertEquals(CallEndReason.DECLINED, fake.getCall(callId).endReason)
    }

    @Test
    fun `incoming call is pushed, answered and connected`() = runTest {
        val fake = newFake()
        val pushes = pushesOf(fake)

        val callId = fake.simulateIncomingCall()
        runCurrent()

        val push = pushes.single() as PushPayload.IncomingCall
        assertEquals(PushPayload.IncomingCall(callId, "user-1", "line-1", "+12025550123", "Alex Rivera", ttlMs = 30_000), push)
        val events = eventsOf(fake, callId)
        advance(10_000)

        fake.offerMedia(callId, MediaOfferRequest("publish", "mic-offer"))
        assertEquals(CallState.CONNECTING, fake.answerCall(callId).state)
        assertEquals(CallState.CONNECTING, fake.answerCall(callId).state)
        advance(400)

        assertEquals(
            listOf(
                CallEvent.State(CallState.RINGING),
                CallEvent.State(CallState.CONNECTING),
                CallEvent.State(CallState.CONNECTED),
                CallEvent.MediaOffer("subscribe", "remote-offer"),
            ),
            events,
        )
        advance(60_000) // the ring timeout was disarmed by the answer
        val info = fake.getCall(callId)
        assertEquals(CallState.CONNECTED, info.state)
        assertEquals(10_400L, info.answeredAt)
        assertEquals(1, pushes.size)
    }

    @Test
    fun `unanswered incoming call times out and enters the change feed`() = runTest {
        val fake = newFake()
        val pushes = pushesOf(fake)
        val before = fake.getChanges(null).cursor
        val callId = fake.simulateIncomingCall("+12025550167")
        assertTrue(fake.getChanges(before).calls.isEmpty())

        advance(30_000)

        assertEquals(1, pushes.size)
        expectError(409, BackendException.CALL_GONE) { fake.answerCall(callId) }
        val newest = fake.getChanges(before).calls.single()
        assertEquals(callId, newest.callId)
        assertEquals(CallDirection.INBOUND, newest.direction)
        assertNull(newest.answeredAt)
    }

    @Test
    fun `declined and cancelled calls end without a push`() = runTest {
        val fake = newFake()
        val pushes = pushesOf(fake)

        val declined = fake.simulateIncomingCall()
        fake.declineCall(declined, DeclineRequest(DeclineReason.DECLINED))
        assertEquals(CallEndReason.DECLINED, fake.getCall(declined).endReason)

        val cancelled = fake.simulateIncomingCall()
        val events = eventsOf(fake, cancelled)
        fake.simulateCallerCancel(cancelled)
        advance(60_000)
        assertEquals(CallEvent.State(CallState.ENDED, CallEndReason.CALLER_CANCELLED), events.last())
        assertEquals(2, pushes.size)
    }

    @Test
    fun `history is seeded and the feed reports each change once`() = runTest {
        val fake = newFake()

        val first = fake.getChanges(null)
        assertFalse(first.hasMore)
        assertEquals(5, first.calls.size)
        assertTrue(first.calls.all { it.state == CallState.ENDED })
        assertTrue(first.calls.any { it.direction == CallDirection.INBOUND && it.answeredAt == null })
        assertEquals(3, first.conversations.size)
        assertTrue(first.messages.all { message -> first.conversations.any { it.id == message.conversationId } })

        assertEquals(ChangesPage(cursor = first.cursor, hasMore = false), fake.getChanges(first.cursor))
        val message = fake.simulateIncomingMessage("+12025550123", "hello")
        val next = fake.getChanges(first.cursor)
        assertEquals(listOf(message), next.messages)
        assertEquals(message.conversationId, next.conversations.single().id)

        expectError(410, BackendException.CURSOR_EXPIRED) { fake.getChanges("x") }
    }

    @Test
    fun `long feed comes in pages`() = runTest {
        val fake = newFake()
        repeat(300) { fake.simulateIncomingMessage("+12025550123", "$it") }

        val pages = mutableListOf(fake.getChanges(null))
        while (pages.last().hasMore) pages += fake.getChanges(pages.last().cursor)

        assertTrue(pages.size > 1)
        val messages = pages.flatMap { it.messages }
        assertEquals(messages.size, messages.distinctBy { it.id }.size)
        assertEquals(300, messages.count { it.text?.toIntOrNull() != null })
        // Every page names the conversations of its messages.
        assertTrue(pages.all { page -> page.messages.all { m -> page.conversations.any { it.id == m.conversationId } } })
    }

    // ---- Messaging ----------------------------------------------------------------------------

    @Test
    fun `reading a message clears the unread count up to it`() = runTest {
        val fake = newFake()
        val seeded = fake.getChanges(null)
        val conversation = seeded.conversations.single { it.unreadCount == 1 }
        assertEquals("line-1:+12025550123", conversation.id)

        fake.markRead(seeded.messages.last { it.conversationId == conversation.id }.id)
        assertEquals(0, fake.getChanges(seeded.cursor).conversations.single().unreadCount)

        val photo = seeded.messages.single { it.media.isNotEmpty() }.media.single()
        assertTrue(fake.downloadMedia(photo.id).isNotEmpty())
    }

    @Test
    fun `sent message goes queued, sent, delivered and is answered`() = runTest {
        val fake = newFake()
        val pushes = pushesOf(fake)
        val request = SendMessageRequest("line-1", listOf("+12025550123"), "ping")

        repeat(2) { fake.sendMessage("m1", request) }
        val queued = fake.message("m1")!!
        assertEquals(MessageStatus.QUEUED, queued.status)
        assertEquals(MessageDirection.OUTBOUND, queued.direction)
        assertEquals("line-1:+12025550123", queued.conversationId)

        advance(700)
        assertEquals(MessageStatus.SENT, fake.message("m1")?.status)
        advance(1_300)
        assertEquals(MessageStatus.DELIVERED, fake.message("m1")?.status)
        assertEquals(listOf<PushPayload>(PushPayload.Message("m1"), PushPayload.Message("m1")), pushes)

        advance(3_000)
        val reply = fake.message((pushes.last() as PushPayload.Message).messageId)!!
        assertEquals(queued.conversationId, reply.conversationId)
        assertEquals(MessageDirection.INBOUND, reply.direction)
        assertEquals(MessageStatus.RECEIVED, reply.status)
        assertEquals("+12025550123", reply.from)
        assertEquals(5_000L, reply.sentAt)
        assertEquals(2, fake.getChanges(null).conversations.single { it.id == reply.conversationId }.unreadCount)
        assertEquals(3, pushes.size) // the duplicate send did not start a second delivery
    }

    @Test
    fun `failed message can be replaced, a sent one cannot`() = runTest {
        val fake = newFake()
        val request = SendMessageRequest("line-2", listOf(FakeBackendApi.NUMBER_UNDELIVERABLE), "hi")
        fake.sendMessage("m1", request)
        expectError(409, BackendException.ALREADY_SENT) { fake.sendMessage("m2", request.copy(replaces = "m1")) }
        advance(60_000)
        assertEquals(MessageStatus.FAILED, fake.message("m1")?.status)
        assertEquals("undeliverable", fake.message("m1")?.errorCode)

        fake.sendMessage("m2", request.copy(replaces = "m1"))
        val changes = fake.getChanges(null)
        assertEquals(listOf("m1"), changes.deletedMessageIds)
        assertTrue(changes.messages.any { it.id == "m2" })

        // The replaced message had not arrived yet; now it comes too late.
        fake.sendMessage("m4", request.copy(replaces = "m3"))
        expectError(409, "replaced") { fake.sendMessage("m3", request) }
    }

    @Test
    fun `media stays in memory and attaches to a new group conversation`() = runTest {
        val fake = newFake()
        val bytes = byteArrayOf(1, 2, 3, 4)

        val ref = fake.uploadMedia(bytes, "image/jpeg", "p.jpg")
        assertEquals(4L, ref.sizeBytes)
        assertArrayEquals(bytes, fake.downloadMedia(ref.id))

        val recipients = listOf("+12025550167", "+12025550142")
        fake.sendMessage("m1", SendMessageRequest("line-1", recipients, mediaIds = listOf(ref.id)))
        fake.sendMessage("m2", SendMessageRequest("line-1", recipients.reversed(), "again"))
        assertEquals(listOf(ref), fake.message("m1")?.media)
        assertEquals("line-1:+12025550142,+12025550167", fake.message("m1")?.conversationId)
        assertEquals(fake.message("m1")?.conversationId, fake.message("m2")?.conversationId)

        expectError(404, "not_found") { fake.downloadMedia("media-x") }
        expectError(404, "not_found") {
            fake.sendMessage("m3", SendMessageRequest("line-1", recipients, mediaIds = listOf("media-x")))
        }
        expectError(400, "invalid_request") { fake.sendMessage("m4", SendMessageRequest("line-1", recipients)) }
    }
}
