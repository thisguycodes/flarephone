package codes.thisguy.apps.flarephone.backend

import java.io.File
import java.net.URI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FakeBackendApiTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun backend(scope: CoroutineScope) = FakeBackendApi(scope, { error("no media") }, File(folder.root, "media"))

    @Test
    fun `a simulated call is pushed encrypted with the key of the sign-in`() = runTest {
        val backend = backend(backgroundScope)
        val key = backend.login(LoginRequest("id-token")).pushKey
        val push = async(start = CoroutineStart.UNDISPATCHED) { backend.pushes.first() }
        val callId = backend.simulateIncomingCall("+12025550123")
        assertEquals(PushPayload.IncomingCall(callId, "line-1", "+12025550123"), PushPayload.decrypt(push.await(), key))
    }

    @Test
    fun `a picture is still there after a restart of the app`() = runTest {
        val picture = folder.newFile().apply { writeText("picture") }
        val backend = backend(backgroundScope)
        backend.sendMessage(
            "m1", SendMessageRequest("line-1", listOf("+12025550123"), null), listOf(MessageFile(picture, "image/png", "a.png")),
        )
        val mediaId = backend.getChanges(null).messages.single { it.id == "m1" }.media.single().id

        assertEquals("picture", File(URI(backend(backgroundScope).mediaUrl(mediaId))).readText())
    }
}
