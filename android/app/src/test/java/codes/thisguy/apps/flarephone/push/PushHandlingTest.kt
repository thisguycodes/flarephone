package codes.thisguy.apps.flarephone.push

import codes.thisguy.apps.flarephone.backend.CallAlert
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.MediaRef
import codes.thisguy.apps.flarephone.backend.QueueItem
import codes.thisguy.apps.flarephone.backend.Sealing
import codes.thisguy.apps.flarephone.backend.SealingKey
import codes.thisguy.apps.flarephone.data.CallRecord
import codes.thisguy.apps.flarephone.data.REMOTE
import codes.thisguy.apps.flarephone.data.SessionState
import codes.thisguy.apps.flarephone.data.TestPhone
import codes.thisguy.apps.flarephone.data.inbound
import codes.thisguy.apps.flarephone.data.missedCall
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PushHandlingTest {
    private val phone = TestPhone()
    private val backend = phone.backend
    private val call = CallAlert("c1", "line1", REMOTE, last = 0)

    @After
    fun tearDown() = phone.db.close()

    private fun message(id: String, vararg media: MediaRef) = backend.put(QueueItem.NewMessage(inbound(id, id, *media)))

    @Test
    fun `an entry in order is stored and announced, restarts the hour and needs no sync`() = runBlocking {
        phone.push(message("m1"))
        phone.push(backend.put(QueueItem.EndedCall(missedCall("c1"))))
        assertEquals(listOf("m1"), phone.notifications.shown.map { it.text })
        assertEquals(listOf("c1" to "ThisGuy"), phone.notifications.missed)
        assertEquals(2, phone.upToDates)
        assertEquals(0, phone.syncRequests)
        assertTrue(backend.reads.isEmpty())
    }

    @Test
    fun `the same entry again changes nothing`() = runBlocking {
        val entry = message("m1")
        repeat(2) { phone.push(entry) }
        assertEquals(1, phone.notifications.shown.size)
        assertEquals(0, phone.syncRequests)
        assertEquals(2, phone.upToDates)
    }

    @Test
    fun `entries in the wrong order are all there after the sync`() = runBlocking {
        val first = message("m1")
        val second = message("m2")
        phone.push(second)
        assertEquals(1 to 0, phone.syncRequests to phone.upToDates)
        phone.push(first)
        phone.sync.run()
        phone.push(second)
        assertEquals(listOf("m1", "m2"), phone.notifications.shown.map { it.text })
        assertTrue(phone.notifications.notices.isEmpty())
    }

    @Test
    fun `an entry without its content, for an unknown key, or with a picture needs a sync`() = runBlocking {
        val large = message("m1")
        phone.push(mapOf("deviceId" to phone.identity.deviceId, "number" to "${large.number}", "previous" to "0"))
        assertEquals(1 to 0, phone.syncRequests to phone.upToDates)
        phone.push(large)

        phone.push(message("m2", MediaRef("image/png")))
        assertEquals(2 to 2, phone.syncRequests to phone.upToDates)
        assertEquals(2, phone.notifications.shown.size)
        phone.sync.run()

        phone.push(backend.put(QueueItem.NewMessage(inbound("m3")), SealingKey.generate().publicKey))
        assertEquals(3, phone.syncRequests)
        // The sync reports it, not the push.
        assertTrue(phone.notifications.notices.isEmpty())
    }

    @Test
    fun `a call shows the contact name`() = runBlocking {
        phone.pushCall(call)
        phone.pushCall(call.copy(from = "+12025550142"))
        assertEquals(listOf(call to "ThisGuy", call.copy(from = "+12025550142") to null), phone.rung)
        assertEquals(0 to 0, phone.syncRequests to phone.upToDates)
    }

    @Test
    fun `a call also shows that entries are missing`() = runBlocking {
        val number = message("m1").number
        phone.pushCall(call.copy(last = number))
        assertEquals(1 to 1, phone.rung.size to phone.syncRequests)
        phone.sync.run()
        phone.pushCall(call.copy(callId = "c2", last = number))
        assertEquals(2 to 1, phone.rung.size to phone.syncRequests)
    }

    @Test
    fun `a push that comes again after the call ended is dropped`() = runBlocking {
        phone.db.callDao().upsert(CallRecord("c1", "telecom-1", "line1", CallDirection.INBOUND, REMOTE, 1, 2, 3, null))
        phone.pushCall(call)
        assertTrue(phone.rung.isEmpty())
        phone.pushCall(call.copy(callId = "c2"))
        assertEquals("c2", phone.rung.single().first.callId)
    }

    @Test
    fun `a call that cannot be read is reported`() = runBlocking {
        phone.pushCall(call, SealingKey.generate().publicKey)
        assertEquals(1, phone.unreadableCalls)
        phone.push(
            mapOf("deviceId" to phone.identity.deviceId, "keyId" to Sealing.keyId(phone.identity.publicKey), "call" to "not base64"),
        )
        assertEquals(2, phone.unreadableCalls)
        assertTrue(phone.rung.isEmpty())
    }

    @Test
    fun `nothing is handled while logged out, for another device, or if it is not ours`() = runBlocking {
        phone.push(message("m1"), deviceId = "earlier")
        phone.push(mapOf("deviceId" to phone.identity.deviceId, "type" to "voicemail"))
        phone.session.state.value = SessionState.LoggedOut
        phone.pushCall(call)
        phone.push(message("m2"))
        assertTrue(phone.rung.isEmpty() && phone.notifications.shown.isEmpty())
        assertEquals(0 to 0, phone.syncRequests to phone.upToDates)
    }

    @Test
    fun `entries are still stored when the user has to sign in again`() = runBlocking {
        phone.session.state.value = phone.session.loggedIn.copy(signInAgain = true)
        phone.push(message("m1"))
        assertEquals(1, phone.notifications.shown.size)
    }
}
