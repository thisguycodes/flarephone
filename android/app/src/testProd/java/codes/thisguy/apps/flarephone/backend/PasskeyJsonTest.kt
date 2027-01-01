package codes.thisguy.apps.flarephone.backend

import androidx.credentials.CreatePublicKeyCredentialRequest
import androidx.credentials.GetPublicKeyCredentialOption
import java.util.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PasskeyJsonTest {
    private fun JsonObject.at(vararg path: String) = path.dropLast(1).fold(this) { json, name -> json.getValue(name).jsonObject }.getValue(path.last())
    private fun JsonObject.text(vararg path: String) = at(*path).jsonPrimitive.content
    private fun bytes(base64Url: String) = Base64.getUrlDecoder().decode(base64Url)

    @Test
    fun `a new passkey never takes the place of an earlier one`() {
        val (first, second) = List(2) { PasskeyJson.creation("thisguy@example.com") }
        assertNotEquals(first.text("user", "id"), second.text("user", "id"))
        assertNotEquals(first.text("challenge"), second.text("challenge"))
        assertEquals("flarephone.app" to "thisguy@example.com", first.text("rp", "id") to first.text("user", "name"))
        assertEquals("required" to "required", first.text("authenticatorSelection", "residentKey") to first.text("authenticatorSelection", "userVerification"))
        // Android's library reads it, too.
        CreatePublicKeyCredentialRequest(first.toString())
    }

    /** A change would lock every backup there is. */
    @Test
    fun `both requests ask for the same secret, for good`() {
        val request = PasskeyJson.request(listOf("a-b_c", "d"))
        for (json in listOf(PasskeyJson.creation("thisguy@example.com"), request)) {
            assertEquals("flarephone/backup-key/passkey/01", bytes(json.text("extensions", "prf", "eval", "first")).decodeToString())
        }
        assertEquals("flarephone.app" to "required", request.text("rpId") to request.text("userVerification"))
        assertEquals(listOf("a-b_c", "d"), request.at("allowCredentials").jsonArray.map { it.jsonObject.text("id") })
        GetPublicKeyCredentialOption(request.toString())
    }

    @Test
    fun `the secret is read, and anything else is none`() {
        val secret = ByteArray(32) { (it * 8).toByte() }
        fun answer(results: String) = """{"id":"a-b","rawId":"a-b","type":"public-key","response":{"signature":"x"},"clientExtensionResults":$results}"""
        fun prf(value: ByteArray) = """{"prf":{"results":{"first":"${Base64.getUrlEncoder().withoutPadding().encodeToString(value)}"}}}"""
        val read = PasskeyJson.secretOf(answer(prf(secret)))!!
        assertEquals("a-b", read.id)
        assertArrayEquals(secret, read.secret)
        for (other in listOf("{}", """{"prf":{}}""", """{"prf":{"enabled":true}}""", """{"prf":{"results":{}}}""", """{"prf":{"results":{"first":"*"}}}""", prf(ByteArray(16)), "[]")) {
            assertNull(other, PasskeyJson.secretOf(answer(other)))
        }
        assertEquals("a-b", PasskeyJson.idOf(answer("""{"prf":{"enabled":true}}""")))
        assertNull(PasskeyJson.idOf("no JSON"))
    }
}
