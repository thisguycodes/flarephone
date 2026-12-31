package codes.thisguy.apps.flarephone.backend

import java.security.GeneralSecurityException
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PushPayloadTest {
    // The worked example in docs/backend-api.yaml (x-fcm-messages).
    private val key = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="
    private val payload = "oKGio6SlpqeoqaqrnToIVDWuIIVADOmwaBepsBfzOnH+22BAvm1H6hPiESPoVCSgnxMZexuvJuQrFuqXIlIialjydhcvO1Rvhlyn1sbT" +
        "6E0Kh8/RxtLNLbr7/Iv/OInZ1tfqGZyiThHWdE1tLO1+lQ=="

    private fun parse(json: String) = BackendJson.decodeFromString(PushPayload.serializer(), json)

    @Test
    fun `the documented example decrypts to the call`() {
        assertEquals(PushPayload.IncomingCall("c_01JFD3", "line_1", "+12025550123"), PushPayload.decrypt(payload, key))
    }

    @Test
    fun `a changed payload, another key and something shorter than a nonce are refused`() {
        val changed = Base64.getDecoder().decode(payload).also { it[20] = (it[20] + 1).toByte() }
        assertThrows(GeneralSecurityException::class.java) {
            PushPayload.decrypt(Base64.getEncoder().encodeToString(changed), key)
        }
        assertThrows(GeneralSecurityException::class.java) { PushPayload.decrypt(payload, key.replaceFirst("AAEC", "AAED")) }
        assertThrows(IllegalArgumentException::class.java) { PushPayload.decrypt("AAAA", key) }
        assertThrows(IllegalArgumentException::class.java) { PushPayload.decrypt("""{"type":"message"}""", key) }
    }

    @Test
    fun `a payload must have a known type and every property, and may have more`() {
        assertEquals(PushPayload.Message, parse("""{"type":"message","future":1}"""))
        assertEquals(
            PushPayload.IncomingCall("c1", "l1", from = ""),
            parse("""{"type":"incoming_call","callId":"c1","lineId":"l1","from":"","future":1}"""),
        )
        val unusable = listOf(
            """{"type":"incoming_call","callId":"c1","from":""}""", """{"type":"voicemail","callId":"c1"}""",
            """{"callId":"c1"}""", "not json",
        )
        for (json in unusable) assertThrows(json, IllegalArgumentException::class.java) { parse(json) }
    }
}
