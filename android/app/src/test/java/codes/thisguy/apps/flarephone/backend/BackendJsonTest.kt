package codes.thisguy.apps.flarephone.backend

import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BackendJsonTest {

    @Test
    fun `defaults are encoded and nulls are omitted`() {
        val media = BackendJson.encodeToJsonElement(MediaRef("media-1", "image/png")).jsonObject
        assertEquals(setOf("id", "contentType"), media.keys)
        val page = BackendJson.encodeToJsonElement(ChangesPage(cursor = "c", hasMore = false)).jsonObject
        assertEquals(setOf("messages", "calls", "cursor", "hasMore"), page.keys)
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
    }
}
