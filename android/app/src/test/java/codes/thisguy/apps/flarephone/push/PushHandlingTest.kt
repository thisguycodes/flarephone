package codes.thisguy.apps.flarephone.push

import codes.thisguy.apps.flarephone.backend.BackendJson
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.LoginResponse
import codes.thisguy.apps.flarephone.backend.PushPayload
import codes.thisguy.apps.flarephone.backend.TokenStore
import codes.thisguy.apps.flarephone.data.CallRecord
import codes.thisguy.apps.flarephone.data.FakeContactNames
import codes.thisguy.apps.flarephone.data.FakeSession
import codes.thisguy.apps.flarephone.data.SessionState
import codes.thisguy.apps.flarephone.telecom.FakeCallDao
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PushHandlingTest {
    private val key = ByteArray(32) { it.toByte() }
    private val session = FakeSession()
    private val tokens = object : TokenStore {
        override var login: LoginResponse? = LoginResponse("token", Base64.getEncoder().encodeToString(key))
    }
    private val callLog = FakeCallDao()
    private val rung = mutableListOf<Pair<PushPayload.IncomingCall, String?>>()
    private var syncs = 0
    private val handler = PushHandler(
        session, tokens, callLog, FakeContactNames(mapOf("+12025550123" to "Ada")),
        ring = { push, name -> rung += push to name }, requestSync = { syncs++ },
    )
    private val call = PushPayload.IncomingCall("c1", "line1", "+12025550123")

    private fun encrypt(json: String, key: ByteArray): String {
        val cipher = Cipher.getInstance(PushPayload.CIPHER)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        return Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(json.encodeToByteArray()))
    }

    private fun handle(push: PushPayload, key: ByteArray = this.key) =
        runBlocking { handler.handle(encrypt(BackendJson.encodeToString(push), key)) }

    @Test
    fun `nothing is handled while logged out`() {
        session.state.value = SessionState.LoggedOut
        handle(call)
        handle(PushPayload.Changes)
        assertTrue(rung.isEmpty())
        assertEquals(0, syncs)
    }

    @Test
    fun `a call shows the contact name`() {
        handle(call)
        handle(call.copy(from = "+12025550142"))
        assertEquals(listOf(call to "Ada", call.copy(from = "+12025550142") to null), rung)
    }

    @Test
    fun `a push for the sign-in before this one, or that is not readable, is ignored`() = runBlocking {
        handle(call, key = ByteArray(32))
        handler.handle("not base64")
        handler.handle(encrypt("""{"type":"voicemail"}""", key))
        assertTrue(rung.isEmpty())
        assertEquals(0, syncs)
    }

    @Test
    fun `a push that comes again after the call ended is dropped`() {
        callLog.records += CallRecord("c1", "telecom-1", "line1", CallDirection.INBOUND, call.from, 1, 2, 3, null)
        handle(call)
        assertTrue(rung.isEmpty())
        handle(call.copy(callId = "c2"))
        assertEquals("c2", rung.single().first.callId)
    }

    @Test
    fun `a push about changes only requests a sync`() {
        handle(PushPayload.Changes)
        assertEquals(1, syncs)
        assertTrue(rung.isEmpty())
    }
}
