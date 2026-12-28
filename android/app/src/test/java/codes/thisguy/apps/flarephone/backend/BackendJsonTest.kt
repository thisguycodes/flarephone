package codes.thisguy.apps.flarephone.backend

import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackendJsonTest {

    private fun <T> roundTrip(serializer: KSerializer<T>, value: T): JsonObject {
        val text = BackendJson.encodeToString(serializer, value)
        assertEquals(value, BackendJson.decodeFromString(serializer, text))
        return BackendJson.parseToJsonElement(text).jsonObject
    }

    private val line = Line("line-1", "+12025550100", "US", "Personal", LineCapabilities(voice = true, sms = true, mms = false))
    private val mediaRef = MediaRef("media-1", "image/png", 68, "a.png")
    private val message = Message(
        id = "msg-1",
        conversationId = "conv-1",
        direction = MessageDirection.OUTBOUND,
        from = "+12025550100",
        to = listOf("+12025550123", "+12025550142"),
        text = "hi",
        media = listOf(mediaRef),
        status = MessageStatus.FAILED,
        errorCode = "undeliverable",
        sentAt = 1_700_000_000_000,
    )
    private val call = CallInfo(
        callId = "call-1",
        direction = CallDirection.INBOUND,
        lineId = "line-1",
        from = "+12025550123",
        to = "+12025550100",
        displayName = "Alex",
        state = CallState.ENDED,
        endReason = CallEndReason.REMOTE_HANGUP,
        startedAt = 1,
        answeredAt = 2,
        endedAt = 3,
    )

    @Test
    fun `auth and account models round-trip`() {
        roundTrip(LoginRequest.serializer(), LoginRequest("sam", "pw"))
        roundTrip(LoginResponse.serializer(), LoginResponse("t"))
        roundTrip(Account.serializer(), Account("user-1", "Sam", listOf(line)))
        roundTrip(IceServersResponse.serializer(), IceServersResponse(listOf(IceServer(listOf("turn:t.example:3478"), "u", "c")), 600))
        roundTrip(ApiError.serializer(), ApiError("call_gone", "gone"))
    }

    @Test
    fun `call models round-trip`() {
        roundTrip(CallInfo.serializer(), call)
        roundTrip(PlaceCallRequest.serializer(), PlaceCallRequest("line-1", "+12025550123"))
        roundTrip(MediaOfferRequest.serializer(), MediaOfferRequest("publish", "v=0"))
        roundTrip(MediaAnswerResponse.serializer(), MediaAnswerResponse("publish", "v=0"))
        roundTrip(RenegotiateRequest.serializer(), RenegotiateRequest("subscribe", "v=0"))
        roundTrip(DeclineRequest.serializer(), DeclineRequest(DeclineReason.BUSY))
        roundTrip(DtmfRequest.serializer(), DtmfRequest("12#"))
    }

    @Test
    fun `messaging models round-trip`() {
        roundTrip(Message.serializer(), message)
        val conversation = Conversation("line-1:+12025550123", "line-1", listOf("+12025550123"), 2)
        roundTrip(Conversation.serializer(), conversation)
        roundTrip(ChangesPage.serializer(), ChangesPage(listOf(message), listOf(conversation), listOf(call), listOf("m0"), "c", true))
        roundTrip(
            SendMessageRequest.serializer(),
            SendMessageRequest("line-1", listOf("+12025550123"), "hi", listOf("media-1"), replaces = "msg-0"),
        )
        roundTrip(MediaRef.serializer(), mediaRef)
    }

    @Test
    fun `defaults are encoded and nulls are omitted`() {
        val registration = roundTrip(DeviceRegistration.serializer(), DeviceRegistration(appVersion = "0.1.0"))
        assertEquals("android", registration.getValue("platform").jsonPrimitive.content)

        val request = roundTrip(SendMessageRequest.serializer(), SendMessageRequest("line-1", listOf("+1")))
        assertFalse("text" in request)
        assertFalse("replaces" in request)
        assertTrue("mediaIds" in request)

        val server = roundTrip(IceServer.serializer(), IceServer(listOf("stun:s.example")))
        assertEquals(setOf("urls"), server.keys)
    }

    @Test
    fun `enums use their wire names`() {
        fun <T> wire(serializer: KSerializer<T>, value: T) = BackendJson.encodeToString(serializer, value).trim('"')

        assertEquals(listOf("inbound", "outbound"), CallDirection.entries.map { wire(CallDirection.serializer(), it) })
        assertEquals(
            listOf("ringing", "dialing", "connecting", "connected", "ended"),
            CallState.entries.map { wire(CallState.serializer(), it) },
        )
        assertEquals(
            listOf(
                "local_hangup", "remote_hangup", "caller_cancelled", "timeout", "declined", "busy",
                "answered_elsewhere", "failed", "unknown",
            ),
            CallEndReason.entries.map { wire(CallEndReason.serializer(), it) },
        )
        assertEquals(listOf("declined", "busy", "failed"), DeclineReason.entries.map { wire(DeclineReason.serializer(), it) })
        assertEquals(listOf("inbound", "outbound"), MessageDirection.entries.map { wire(MessageDirection.serializer(), it) })
        assertEquals(
            listOf("queued", "sent", "delivered", "failed", "received"),
            MessageStatus.entries.map { wire(MessageStatus.serializer(), it) },
        )
        for (reason in CallEndReason.entries) {
            assertEquals(reason, BackendJson.decodeFromString(CallEndReason.serializer(), "\"${wire(CallEndReason.serializer(), reason)}\""))
        }
    }

    @Test
    fun `call events are polymorphic on type`() {
        val ended = BackendJson.decodeFromString(CallEvent.serializer(), """{"type":"state","state":"ended","endReason":"caller_cancelled"}""")
        assertEquals(CallEvent.State(CallState.ENDED, CallEndReason.CALLER_CANCELLED), ended)

        val ringing = BackendJson.decodeFromString(CallEvent.serializer(), """{"type":"state","state":"ringing"}""")
        assertEquals(CallEvent.State(CallState.RINGING), ringing)

        val offer = BackendJson.decodeFromString(
            CallEvent.serializer(),
            """{"type":"media_offer","session":"subscribe","sdpOffer":"v=0\r\n","future":1}""",
        )
        assertEquals(CallEvent.MediaOffer("subscribe", "v=0\r\n"), offer)

        val encoded = roundTrip(CallEvent.serializer(), CallEvent.MediaOffer("subscribe", "v=0"))
        assertEquals("media_offer", encoded.getValue("type").jsonPrimitive.content)
        assertEquals("state", roundTrip(CallEvent.serializer(), CallEvent.State(CallState.CONNECTED)).getValue("type").jsonPrimitive.content)
    }

    @Test
    fun `unknown keys are ignored and unknown optional enum values fall back`() {
        val info = BackendJson.decodeFromString(
            CallInfo.serializer(),
            """{"callId":"c","direction":"outbound","lineId":"l","from":"+1","to":"+2","state":"ended",
               "endReason":"abducted_by_aliens","startedAt":5,"recordingUrl":"https://x"}""",
        )
        assertEquals(CallState.ENDED, info.state)
        assertNull(info.endReason)
        assertNull(info.answeredAt)
        assertEquals(
            ChangesPage(cursor = "c", hasMore = false),
            BackendJson.decodeFromString(ChangesPage.serializer(), """{"cursor":"c","hasMore":false}"""),
        )
        assertEquals(ApiError("line_busy"), BackendJson.decodeFromString(ApiError.serializer(), """{"code":"line_busy"}"""))
        assertEquals("x", BackendJson.decodeFromString(String.serializer(), "\"x\""))
    }
}
