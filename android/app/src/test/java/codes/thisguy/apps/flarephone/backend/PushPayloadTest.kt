package codes.thisguy.apps.flarephone.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PushPayloadTest {
    private fun decode(json: String) = PushPayload.decode(mapOf("payload" to json))

    private fun call(ttlMs: String = "27000", from: String = "+12025550123") =
        decode("""{"type":"incoming_call","callId":"c1","userId":"u1","lineId":"l1","from":"$from","ttlMs":$ttlMs}""")

    @Test
    fun `incoming call`() {
        // The example in docs/backend-api.md, with a property this build does not know.
        assertEquals(
            PushPayload.IncomingCall("c_01JFD3", "u_1", "line_1", "+12025550123", "Ada Lovelace", 27_000),
            decode(
                """{"type":"incoming_call","callId":"c_01JFD3","userId":"u_1","lineId":"line_1","from":"+12025550123",""" +
                    """"displayName":"Ada Lovelace","ttlMs":27000,"future":1}""",
            ),
        )
        assertEquals(PushPayload.IncomingCall("c1", "u1", "l1", "", null, 27_000), call(from = ""))
    }

    @Test
    fun `ring time is the ttl, capped`() {
        assertEquals(27_000L, (call() as PushPayload.IncomingCall).ringTimeoutMs)
        assertEquals(PushPayload.IncomingCall.MAX_RING_MS, (call("3600000") as PushPayload.IncomingCall).ringTimeoutMs)
    }

    @Test
    fun `message`() {
        assertEquals(PushPayload.Message("m1"), decode("""{"type":"message","messageId":"m1"}"""))
    }

    @Test
    fun `payloads this build cannot use are ignored`() {
        assertNull(call(ttlMs = "0"))
        assertNull(call(ttlMs = "\"soon\""))
        assertNull(decode("""{"type":"incoming_call","callId":"c1","userId":"u1","from":"","ttlMs":1}"""))
        assertNull(decode("""{"type":"incoming_call","callId":"c1","lineId":"l1","from":"","ttlMs":1}"""))
        assertNull(decode("""{"type":"message"}"""))
        assertNull(decode("""{"type":"voicemail","callId":"c1"}"""))
        assertNull(decode("""{"callId":"c1"}"""))
        assertNull(decode("not json"))
        assertNull(PushPayload.decode(mapOf("type" to "message", "messageId" to "m1")))
        assertNull(PushPayload.decode(emptyMap()))
    }
}
