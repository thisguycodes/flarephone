package codes.thisguy.apps.flarephone.backend

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class FakeBackendPushTest {
    @Test
    fun `a simulated call is pushed encrypted with the key of the sign-in`() = runTest {
        val backend = FakeBackendApi(backgroundScope) { error("no media") }
        val key = backend.login(LoginRequest("user", "password")).pushKey
        val push = async(start = CoroutineStart.UNDISPATCHED) { backend.pushes.first() }
        val callId = backend.simulateIncomingCall("+12025550123")
        assertEquals(PushPayload.IncomingCall(callId, "line-1", "+12025550123"), PushPayload.decrypt(push.await(), key))
    }
}
