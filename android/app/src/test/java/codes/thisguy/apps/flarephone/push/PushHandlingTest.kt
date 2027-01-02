package codes.thisguy.apps.flarephone.push

import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.backend.QueueItem
import codes.thisguy.apps.flarephone.backend.SealingKey
import codes.thisguy.apps.flarephone.data.SessionState
import codes.thisguy.apps.flarephone.data.TestPhone
import codes.thisguy.apps.flarephone.data.ended
import codes.thisguy.apps.flarephone.data.inbound
import codes.thisguy.apps.flarephone.data.started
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

    @After
    fun tearDown() = phone.close()

    private fun message(id: String) = backend.put(QueueItem.NewMessage(inbound(id)))

    @Test
    fun `an entry in order is stored and announced, restarts the hour and is confirmed by a sync`() = runBlocking {
        phone.push(message("m1"))
        phone.push(backend.put(started("c1")))
        phone.push(backend.put(ended("c1")))
        assertEquals(listOf("m1"), phone.notifications.shown.map { it.text })
        assertEquals(listOf("c1" to "ThisGuy"), phone.notifications.missed)
        assertEquals(3 to 3, phone.upToDates to phone.syncRequests)
        // The push itself uses no network.
        assertTrue(backend.reads.isEmpty() && backend.confirmed.isEmpty())
        phone.sync.run()
        assertEquals(listOf(phone.last()), backend.confirmed.map { it.number })
    }

    @Test
    fun `the same entry again changes nothing`() = runBlocking {
        val entry = message("m1")
        repeat(2) { phone.push(entry) }
        assertEquals(1, phone.notifications.shown.size)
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
    fun `an entry without its content or for an unknown key is left to the sync`() = runBlocking {
        val large = message("m1")
        phone.push(mapOf("deviceId" to phone.identity.deviceId, "number" to "${large.number}", "previous" to "0"))
        assertEquals(1 to 0, phone.syncRequests to phone.upToDates)
        phone.push(large)
        phone.push(backend.put(QueueItem.NewMessage(inbound("m2")), SealingKey.generate().publicKey))
        assertEquals(3 to 1, phone.syncRequests to phone.upToDates)
        // The sync reports it, not the push.
        assertTrue(phone.notifications.notices.isEmpty())
    }

    @Test
    fun `a call rings with the contact name and is stored`() = runBlocking {
        val unknown = started("c2").copy(remoteNumber = "+12025550142")
        phone.push(backend.put(started("c1")))
        phone.push(backend.put(unknown))
        assertEquals(listOf(started("c1") to "ThisGuy", unknown to null), phone.rung)
        assertEquals(listOf("c1", "c2"), phone.db.callDao().all().map { it.callId })
    }

    @Test
    fun `a call rings although entries before it are missing, and once`() = runBlocking {
        message("m1")
        phone.push(backend.put(started("c1")))
        assertEquals(1 to 1, phone.rung.size to phone.syncRequests)
        phone.sync.run()
        assertEquals(listOf("m1"), phone.notifications.shown.map { it.text })
        assertEquals("c1", phone.db.callDao().all().single().callId)
        assertEquals(1, phone.rung.size)
    }

    @Test
    fun `a call that the queue brings does not ring, its push does`() = runBlocking {
        val entry = backend.put(started("c1"))
        phone.sync.run()
        assertTrue(phone.rung.isEmpty())
        phone.push(entry)
        assertEquals(1, phone.rung.size)
    }

    @Test
    fun `a call that is over does not ring`() = runBlocking {
        val entry = backend.put(started("c1"))
        backend.put(ended("c1"))
        phone.sync.run()
        phone.push(entry)
        assertTrue(phone.rung.isEmpty())
        assertEquals(1, phone.notifications.missed.size)
    }

    @Test
    fun `a call that found the line busy does not ring and is announced as missed`() = runBlocking {
        backend.put(started("c1"))
        phone.push(backend.put(ended("c1", CallEndReason.BUSY)))
        assertEquals(1, phone.syncRequests)
        phone.sync.run()
        assertTrue(phone.rung.isEmpty())
        assertEquals(listOf("c1" to "ThisGuy"), phone.notifications.missed)
    }

    /** Nothing of it is needed to ring, and it may take long to open. */
    @Test
    fun `a call rings on a locked phone without the messages, also if the process is new, and not once it is over`() = runBlocking {
        phone.close()
        phone.lock()
        val new = TestPhone(name = phone.name)
        try {
            val entry = new.backend.put(started("c1"))
            new.push(entry)
            assertEquals(listOf(started("c1") to "ThisGuy"), new.rung)
            new.push(new.backend.put(ended("c1")))
            new.push(entry)
            assertEquals(1, new.rung.size)
            assertEquals(listOf("c1" to "ThisGuy"), new.notifications.missed)
            new.unlock()
            new.push(entry)
            assertEquals(1, new.rung.size)
            assertEquals(1, new.notifications.missed.size)
            assertTrue(new.db.callDao().all().single().missed)
        } finally {
            new.close()
        }
    }

    @Test
    fun `an own call does not ring`() = runBlocking {
        phone.push(backend.put(started("c1", CallDirection.OUTBOUND)))
        assertTrue(phone.rung.isEmpty())
        assertEquals(1, phone.db.callDao().all().size)
    }

    @Test
    fun `without a token a call is stored and does not ring`() = runBlocking {
        phone.identity.replace(phone.identity.token.value!!, null)
        phone.session.state.value = phone.session.loggedIn.copy(signInAgain = true)
        phone.push(backend.put(started("c1")))
        assertTrue(phone.rung.isEmpty())
        phone.push(backend.put(ended("c1")))
        assertEquals(1, phone.notifications.missed.size)
    }

    @Test
    fun `nothing is handled while logged out, for another device, or if it is not ours`() = runBlocking {
        phone.push(message("m1"), deviceId = "earlier")
        phone.push(mapOf("deviceId" to phone.identity.deviceId, "type" to "voicemail"))
        phone.session.state.value = SessionState.LoggedOut
        phone.push(backend.put(started("c1")))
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
