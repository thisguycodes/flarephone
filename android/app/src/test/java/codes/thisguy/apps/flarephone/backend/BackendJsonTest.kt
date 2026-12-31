package codes.thisguy.apps.flarephone.backend

import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BackendJsonTest {

    @Test
    fun `nulls are omitted`() {
        val media = BackendJson.encodeToJsonElement(MediaRef("image/png")).jsonObject
        assertEquals(setOf("contentType"), media.keys)
    }

    @Test
    fun `call events are polymorphic on type`() {
        val ended = BackendJson.decodeFromString(CallEvent.serializer(), """{"type":"state","state":"ended","endReason":"caller_cancelled"}""")
        assertEquals(CallEvent.State(CallState.ENDED, CallEndReason.CALLER_CANCELLED), ended)

        val ringing = BackendJson.decodeFromString(CallEvent.serializer(), """{"type":"state","state":"ringing"}""")
        assertEquals(CallEvent.State(CallState.RINGING), ringing)

        val offer = BackendJson.decodeFromString(
            CallEvent.serializer(),
            """{"type":"media_offer","sdpOffer":"v=0\r\n","future":1}""",
        )
        assertEquals(CallEvent.MediaOffer("v=0\r\n"), offer)
    }

    @Test
    fun `queue items are polymorphic on type`() {
        val items = mapOf(
            """{"type":"status","messageId":"m1","attempt":2,"status":"delivered"}""" to
                QueueItem.NewStatus("m1", 2, MessageStatus.DELIVERED),
            """{"type":"call","call":{"callId":"c1","direction":"inbound","lineId":"l1","from":"","to":"+1","startedAt":5}}""" to
                QueueItem.EndedCall(CallInfo("c1", CallDirection.INBOUND, "l1", "", "+1", startedAt = 5)),
            """{"type":"read","messageIds":["m1"],"future":1}""" to QueueItem.Read(listOf("m1")),
            """{"type":"lines","lines":[{"id":"l1","number":"+1","countryIso":"US","label":"Work"}]}""" to
                QueueItem.Lines(listOf(Line("l1", "+1", "US", "Work"))),
        )
        for ((json, item) in items) assertEquals(item, BackendJson.decodeFromString<QueueItem>(json))
    }

    @Test
    fun `unknown keys are ignored and unknown optional enum values fall back`() {
        val info = BackendJson.decodeFromString(
            CallInfo.serializer(),
            """{"callId":"c","direction":"outbound","lineId":"l","from":"+1","to":"+2",
               "endReason":"abducted_by_aliens","startedAt":5,"recordingUrl":"https://x"}""",
        )
        assertEquals(CallDirection.OUTBOUND, info.direction)
        assertNull(info.endReason)
        assertNull(info.answeredAt)
        assertEquals(ApiError("line_busy"), BackendJson.decodeFromString(ApiError.serializer(), """{"code":"line_busy"}"""))
    }
}
