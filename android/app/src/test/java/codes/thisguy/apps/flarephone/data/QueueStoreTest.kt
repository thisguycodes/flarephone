package codes.thisguy.apps.flarephone.data

import android.database.SQLException
import codes.thisguy.apps.flarephone.Notice
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.backend.MediaRef
import codes.thisguy.apps.flarephone.backend.Message
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.backend.QueueEntry
import codes.thisguy.apps.flarephone.backend.QueueItem
import codes.thisguy.apps.flarephone.backend.Sealing
import codes.thisguy.apps.flarephone.backend.SealingKey
import codes.thisguy.apps.flarephone.data.Attachment.Place
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class QueueStoreTest {
    private val phone = TestPhone()
    private val backend = phone.backend
    private val notifications = phone.notifications

    @After
    fun tearDown() = phone.db.close()

    private fun put(message: Message) = backend.put(QueueItem.NewMessage(message))

    /** Stores everything in the queue, from the start. */
    private suspend fun storeAll(after: Long = 0) = phone.queue.store(backend.entries, after)

    @Test
    fun `a new inbound message is unread and announced, with the contact name`() = runBlocking {
        put(inbound("m1", text = null, MediaRef("image/png", "a.png")))
        storeAll()

        val stored = phone.thread().single()
        assertEquals(ReadState.UNREAD, stored.read)
        assertEquals(listOf(Attachment("image/png", "a.png", Place.AT_SERVER, phone.last())), stored.attachments)
        assertEquals(listOf(RecordingNotifications.Shown(THREAD, REMOTE, "ThisGuy", "Photo", group = false)), notifications.shown)
    }

    @Test
    fun `an entry is stored once, whether it comes by push or from the queue`() = runBlocking {
        val first = put(inbound("m1"))
        val second = put(inbound("m2"))
        assertTrue(phone.queue.accept(first))
        assertTrue(phone.queue.accept(first))
        storeAll()
        assertTrue(phone.queue.accept(second))
        assertEquals(listOf("m1", "m2"), notifications.shown.map { it.text })
        assertEquals(second.number, phone.last())
    }

    @Test
    fun `what does not follow the last entry, or came without its content, is left to the queue`() = runBlocking {
        val first = put(inbound("m1"))
        val second = put(inbound("m2"))
        assertFalse(phone.queue.accept(second))
        assertFalse(phone.queue.accept(QueueEntry(first.number, first.previous)))
        assertFalse(phone.queue.accept(first.copy(keyId = "0011223344556677")))
        assertEquals(0L, phone.last())
        assertTrue(phone.thread().isEmpty())
        assertTrue(notifications.notices.isEmpty())
    }

    @Test
    fun `own messages are neither unread nor announced`() = runBlocking {
        put(outbound("m1", MessageStatus.SENT))
        storeAll()
        assertEquals(ReadState.READ, phone.thread().single().read)
        assertTrue(notifications.shown.isEmpty())
    }

    @Test
    fun `a burst is announced in one go, oldest first`() = runBlocking {
        for (i in 9L downTo 1L) put(inbound("m$i", sentAt = i))
        storeAll()
        assertEquals((1..9).map { "m$it" }, notifications.shown.map { it.text })
        assertEquals(1, notifications.posts)
    }

    @Test
    fun `a group has one conversation, whatever the order of its people`() = runBlocking {
        put(inbound("m1").copy(participants = listOf("+12025550142", REMOTE)))
        put(inbound("m2").copy(participants = listOf(REMOTE, "+12025550142")))
        storeAll()
        assertEquals(setOf(OTHER), notifications.shown.map { it.conversationId }.toSet())
        assertTrue(notifications.shown.all { it.group })
    }

    @Test
    fun `what was already read elsewhere is not announced`() = runBlocking {
        put(inbound("m1"))
        put(inbound("m2"))
        backend.put(QueueItem.Read(listOf("m1")))
        storeAll()
        assertEquals(listOf("m2"), notifications.shown.map { it.text })
        assertEquals(listOf(ReadState.READ, ReadState.UNREAD), phone.thread().map { it.read })
        // One is still unread.
        assertTrue(notifications.cancelled.isEmpty())
    }

    @Test
    fun `reading everything on another phone removes the notification`() = runBlocking {
        phone.queue.accept(put(inbound("m1")))
        phone.queue.accept(put(inbound("m2")))
        phone.queue.accept(backend.put(QueueItem.Read(listOf("m1"))))
        assertTrue(notifications.cancelled.isEmpty())
        phone.queue.accept(backend.put(QueueItem.Read(listOf("m2", "unknown"))))
        assertEquals(listOf(THREAD), notifications.cancelled)
    }

    @Test
    fun `the message of another entry keeps the files and the read mark`() = runBlocking {
        phone.queue.accept(put(inbound("m1", "look", MediaRef("image/png"))))
        phone.db.messageDao().setPlace("m1", 0, Place.HERE, from = Place.AT_SERVER)
        phone.messages.markRead(THREAD)
        phone.queue.accept(put(inbound("m1", "look", MediaRef("image/png"))))
        val stored = phone.thread().single()
        assertEquals(Place.HERE, stored.attachments.single().place)
        assertEquals(ReadState.READ_HERE, stored.read)
        assertEquals(1, notifications.shown.size)
    }

    @Test
    fun `a status counts only if it is not older than what is known`() = runBlocking {
        suspend fun status(attempt: Int, status: MessageStatus): Pair<Int, MessageStatus> {
            assertTrue(phone.queue.accept(backend.put(QueueItem.NewStatus("m1", attempt, status))))
            return phone.thread().single().let { it.attempt to it.status }
        }
        phone.queue.accept(put(outbound("m1", MessageStatus.SENT)))
        assertEquals(1 to MessageStatus.FAILED, status(1, MessageStatus.FAILED))
        assertEquals(1 to MessageStatus.FAILED, status(1, MessageStatus.SENT))

        phone.messages.retry("m1")
        // A late report about the first attempt.
        assertEquals(2 to MessageStatus.QUEUED, status(1, MessageStatus.DELIVERED))
        assertEquals(2 to MessageStatus.SENT, status(2, MessageStatus.SENT))
        assertEquals(2 to MessageStatus.DELIVERED, status(2, MessageStatus.DELIVERED))
        // The same for a whole message.
        phone.queue.accept(put(outbound("m1", MessageStatus.SENT, attempt = 1)))
        assertEquals(2 to MessageStatus.DELIVERED, phone.thread().single().let { it.attempt to it.status })
        assertTrue(phone.queue.accept(backend.put(QueueItem.NewStatus("unknown", 1, MessageStatus.DELIVERED))))
    }

    @Test
    fun `everything once more from the start announces nothing and takes nothing back`() = runBlocking {
        put(inbound("m1"))
        put(outbound("m2", MessageStatus.SENT))
        backend.put(QueueItem.NewStatus("m2", 1, MessageStatus.DELIVERED))
        backend.put(started("c1"))
        backend.put(ended("c1"))
        storeAll()
        phone.messages.markRead(THREAD)
        val before = phone.thread()
        val announced = notifications.shown.size to notifications.missed.size

        phone.db.stateDao().save(phone.db.stateDao().get()!!.copy(last = 0))
        storeAll()
        assertEquals(before, phone.thread())
        assertEquals(announced, notifications.shown.size to notifications.missed.size)
        assertEquals(backend.entries.last().number, phone.last())
    }

    @Test
    fun `calls are added to the history without losing the telecom id`() = runBlocking {
        val dao = phone.db.callDao()
        dao.insertStart(CallStart("c1", "telecom-1", "line1", CallDirection.OUTBOUND, REMOTE, startedAt = 90))
        backend.put(started("c1", CallDirection.OUTBOUND))
        backend.put(started("c2"))
        backend.put(ended("c1", CallEndReason.REMOTE_HANGUP, answeredAt = 110))
        storeAll()

        assertEquals(
            listOf(
                CallRecord("c1", "telecom-1", "line1", CallDirection.OUTBOUND, REMOTE, 100, 110, 120, CallEndReason.REMOTE_HANGUP),
                CallRecord("c2", null, "line1", CallDirection.INBOUND, REMOTE, 100, null, null, null),
            ),
            dao.all(),
        )
    }

    @Test
    fun `an end that comes before its start announces nothing and is not lost`() = runBlocking {
        phone.queue.accept(backend.put(ended("c1")))
        assertTrue(phone.db.callDao().all().isEmpty())
        phone.queue.accept(backend.put(started("c1")))
        assertTrue(phone.db.callDao().all().single().missed)
        phone.queue.accept(backend.put(ended("c1")))
        assertTrue(notifications.missed.isEmpty())
    }

    @Test
    fun `a missed call the phone did not see is announced once, others are not`() = runBlocking {
        val dao = phone.db.callDao()
        dao.insertStart(started("rang").toStart("telecom-1"))
        dao.end(CallEnd("rang", null, 130, CallEndReason.TIMEOUT), fromBackend = false)
        val entries = listOf(
            started("c1"), ended("c1"), started("c1"), ended("c1"), ended("rang"),
            started("answered"), ended("answered", CallEndReason.REMOTE_HANGUP, answeredAt = 110),
            started("declined"), ended("declined", CallEndReason.DECLINED),
            started("own", CallDirection.OUTBOUND), ended("own", CallEndReason.TIMEOUT),
        )
        for (entry in entries) phone.queue.accept(backend.put(entry))
        assertEquals(listOf("c1" to "ThisGuy"), notifications.missed)
        assertEquals(5, dao.all().size)
    }

    @Test
    fun `the backend decides which lines there are`() = runBlocking {
        phone.queue.accept(backend.put(QueueItem.Lines(FakeBackend.LINES)))
        phone.db.stateDao().selectLine("line2")
        phone.queue.accept(backend.put(QueueItem.Lines(FakeBackend.LINES.take(1))))
        val state = phone.db.stateDao().get()!!
        assertEquals(FakeBackend.LINES.take(1), state.lines)
        // The choice was not forgotten.
        assertEquals("line2", state.selectedLineId)
    }

    @Test
    fun `what cannot be opened is reported and does not hold up the rest`() = runBlocking {
        backend.put(QueueItem.NewMessage(inbound("lost")), SealingKey.generate().publicKey)
        backend.append(Sealing.keyId(phone.identity.publicKey), "not base64")
        put(inbound("m1"))
        storeAll()
        assertEquals(listOf("m1"), phone.thread().map { it.id })
        assertEquals(backend.entries.last().number, phone.last())
        assertEquals(listOf(Notice.UNREADABLE_ENTRY), notifications.notices)
    }

    @Test
    fun `entries that were deleted unseen are reported once`() = runBlocking {
        phone.queue.accept(put(inbound("m1")))
        val known = phone.last()
        put(inbound("deleted"))
        put(inbound("m3"))
        put(inbound("m4"))
        phone.queue.store(backend.entries.drop(2), known)
        assertEquals(listOf(Notice.GAP), notifications.notices)
        phone.queue.store(emptyList(), phone.last())
        phone.queue.accept(put(inbound("m5")))
        assertEquals(1, notifications.notices.size)
    }

    @Test
    fun `an entry and its number are stored together or not at all`() = runBlocking {
        put(inbound("m1"))
        val sql = phone.db.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER broken BEFORE UPDATE ON state BEGIN SELECT RAISE(ABORT, 'broken'); END")
        try {
            storeAll()
            fail("expected an exception")
        } catch (e: SQLException) {
            assertTrue(phone.thread().isEmpty())
            assertTrue(notifications.shown.isEmpty())
        }
        sql.execSQL("DROP TRIGGER broken")
        storeAll()
        assertEquals(listOf("m1"), notifications.shown.map { it.text })
    }

    @Test
    fun `without a sign-in nothing is stored`() = runBlocking {
        phone.db.clearAllTables()
        assertFalse(phone.queue.accept(put(inbound("m1"))))
        storeAll()
        assertTrue(phone.thread().isEmpty())
    }
}
