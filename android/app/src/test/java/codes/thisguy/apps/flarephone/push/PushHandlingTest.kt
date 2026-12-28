package codes.thisguy.apps.flarephone.push

import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.PushPayload
import codes.thisguy.apps.flarephone.data.CallRecord
import codes.thisguy.apps.flarephone.data.FakeBackend
import codes.thisguy.apps.flarephone.data.FakeContactNames
import codes.thisguy.apps.flarephone.data.FakeSession
import codes.thisguy.apps.flarephone.data.SessionState
import codes.thisguy.apps.flarephone.telecom.AnswerSource
import codes.thisguy.apps.flarephone.telecom.CallManager
import codes.thisguy.apps.flarephone.telecom.CallUiState
import codes.thisguy.apps.flarephone.telecom.FakeCallLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PushHandlingTest {
    private class Calls : CallManager {
        val pushes = mutableListOf<PushPayload.IncomingCall>()
        override val call = MutableStateFlow<CallUiState?>(null)
        override fun register() = Unit
        override fun placeCall(lineId: String, number: String, displayName: String?) = Unit
        override fun onIncomingCallPush(push: PushPayload.IncomingCall) {
            pushes += push
        }

        override fun answer(callId: String, source: AnswerSource) = Unit
        override fun decline() = Unit
        override fun hangup() = Unit
        override fun setMuted(muted: Boolean) = Unit
        override fun setHeld(held: Boolean) = Unit
        override fun selectRoute(routeId: String) = Unit
        override fun sendDtmf(digits: String) = Unit
        override fun setCallScreenResumed(resumed: Boolean) = Unit
        override suspend fun endCall() = Unit
    }

    private val session = FakeSession(FakeBackend())
    private val calls = Calls()
    private val callLog = FakeCallLog()
    private var syncs = 0
    private val handler =
        PushHandler(session, calls, callLog, FakeContactNames(mapOf("+12025550123" to "Ada")), requestSync = { syncs++ })
    private val call = PushPayload.IncomingCall("c1", "u1", "line1", "+12025550123", "A. LOVELACE", ttlMs = 30_000)
    private val message = PushPayload.Message("m1")

    private fun handle(push: PushPayload) = runBlocking { handler.handle(push) }

    @Test
    fun `nothing is handled while logged out`() {
        session.state.value = SessionState.LoggedOut
        handle(call)
        handle(message)
        assertTrue(calls.pushes.isEmpty())
        assertEquals(0, syncs)
    }

    @Test
    fun `a call shows the contact name, else the name in the push`() {
        handle(call)
        handle(call.copy(from = "+12025550142"))
        assertEquals(listOf<String?>("Ada", "A. LOVELACE"), calls.pushes.map { it.displayName })
    }

    @Test
    fun `a call for another user is dropped, one for a line the app does not know yet is not`() {
        // A registration left over from the account that was signed in before.
        handle(call.copy(userId = "u2"))
        assertTrue(calls.pushes.isEmpty())
        handle(call.copy(lineId = "new-line"))
        assertEquals("new-line", calls.pushes.single().lineId)
    }

    @Test
    fun `a push that comes again after the call ended is dropped`() {
        callLog.records += CallRecord("c1", "telecom-1", "line1", CallDirection.INBOUND, call.from, null, 1, 2, 3, null)
        handle(call)
        assertTrue(calls.pushes.isEmpty())
        handle(call.copy(callId = "c2"))
        assertEquals("c2", calls.pushes.single().callId)
    }

    @Test
    fun `a message push only requests a sync`() {
        handle(message)
        assertEquals(1, syncs)
        assertTrue(calls.pushes.isEmpty())
    }
}
