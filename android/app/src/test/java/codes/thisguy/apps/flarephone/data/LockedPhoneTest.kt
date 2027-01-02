package codes.thisguy.apps.flarephone.data

import android.net.Uri
import codes.thisguy.apps.flarephone.Notice
import codes.thisguy.apps.flarephone.TestEncryption
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.CallDirection
import codes.thisguy.apps.flarephone.backend.CallEndReason
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.backend.QueueItem
import codes.thisguy.apps.flarephone.backend.SealingKey
import codes.thisguy.apps.flarephone.setLocked
import java.io.File
import java.security.GeneralSecurityException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** What goes on while the phone is locked, and what is made of it once it is unlocked. */
@RunWith(RobolectricTestRunner::class)
class LockedPhoneTest {
    private val phones = mutableListOf<TestPhone>()
    private fun newPhone() = TestPhone().also(phones::add)
    private val phone = newPhone()
    private val backend = phone.backend
    private val notifications = phone.notifications

    @After
    fun tearDown() {
        TestEncryption.keystoreLocked = false
        phones.forEach { it.close() }
    }

    private suspend fun TestPhone.receive(vararg items: QueueItem) = items.forEach { assertTrue(queue.accept(backend.put(it))) }
    private fun message(id: String) = QueueItem.NewMessage(inbound(id))
    private suspend fun TestPhone.stored() = db.messageDao().all() to db.callDao().all()

    @Test
    fun `a text is announced without its words, which are filled in after unlocking`() = runBlocking {
        phone.receive(message("before"))
        phone.lock()
        phone.receive(message("m1"), message("m2"))
        // The database is open, but nobody touches it.
        assertEquals(listOf("before"), phone.thread().map { it.id })
        assertEquals(listOf("before", null, null), notifications.shown.map { it.text })
        assertEquals("ThisGuy", notifications.shown.last().name)
        for (row in phone.phone.waitingDao().all()) assertNull((row.item as QueueItem.NewMessage).message.text)

        phone.unlock()
        assertEquals(listOf("before", "m1", "m2"), phone.thread().map { it.text })
        assertEquals(listOf("m1", "m2"), notifications.filledIn)
        assertEquals(3, notifications.shown.size)
        assertEquals(emptyList<Any>(), phone.phone.waitingDao().all())
    }

    /** Whether the phone is locked makes no difference to what is stored and, but for the texts, to what is announced. */
    @Test
    fun `in the end everything is as if the phone had never been locked`() = runBlocking {
        val cases = listOf(
            listOf(message("m1"), message("m1"), QueueItem.NewMessage(outbound("m2", MessageStatus.SENT))),
            listOf(message("m1"), message("m2"), QueueItem.Read(listOf("m1"))),
            listOf(message("m1"), QueueItem.Read(listOf("m1")), message("m2")),
            listOf(QueueItem.Read(listOf("m1")), message("m1")),
            listOf(message("m1"), message("m2"), QueueItem.Read(listOf("m1", "m2"))),
            listOf(QueueItem.NewMessage(outbound("m1", MessageStatus.SENT)), QueueItem.NewStatus("m1", 1, MessageStatus.DELIVERED)),
            listOf(QueueItem.NewStatus("m1", 1, MessageStatus.DELIVERED), QueueItem.NewMessage(outbound("m1", MessageStatus.SENT))),
            listOf(started("c1"), ended("c1")),
            listOf(ended("c1"), started("c1"), ended("c1")),
            listOf(started("c1"), ended("c1"), started("c1"), ended("c1", CallEndReason.REMOTE_HANGUP, answeredAt = 110)),
            listOf(started("c1"), ended("c1", CallEndReason.ANSWERED_ELSEWHERE), started("c2"), ended("c2", CallEndReason.BUSY)),
            listOf(started("c1", CallDirection.OUTBOUND), ended("c1", CallEndReason.TIMEOUT)),
            listOf(QueueItem.Lines(FakeBackend.LINES), message("m1")),
        )
        for (items in cases) {
            val usual = newPhone().also { it.receive(*items.toTypedArray()) }
            // All at once or one by one, and locked for only a part of it.
            for (lockedFor in 1..items.size) for (together in listOf(false, true)) {
                val locked = newPhone()
                locked.lock()
                val first = items.take(lockedFor)
                if (together) locked.queue.store(first.map(locked.backend::put), after = 0) else locked.receive(*first.toTypedArray())
                locked.unlock()
                locked.receive(*items.drop(lockedFor).toTypedArray())
                repeat(2) { locked.queue.settle() }
                val case = "$items, locked for the first $lockedFor"
                assertEquals(case, usual.stored(), locked.stored())
                assertEquals(case, usual.state().lines, locked.state().lines)
                assertEquals(case, usual.notifications.missed, locked.notifications.missed)
                if (!together) assertEquals(case, usual.notifications.shown.map { it.copy(text = null) }, locked.notifications.shown.map { it.copy(text = null) })
            }
        }
    }

    @Test
    fun `a text that is read on another phone disappears, and is not announced if that is known at once`() = runBlocking {
        phone.receive(message("before"))
        phone.lock()
        phone.receive(message("m1"), QueueItem.Read(listOf("before")))
        assertEquals(emptyList<String>(), notifications.cancelled)
        phone.receive(QueueItem.Read(listOf("before", "m1")))
        assertEquals(listOf(THREAD), notifications.cancelled)
        phone.queue.store(listOf(backend.put(message("m2")), backend.put(QueueItem.Read(listOf("m2")))), phone.last())
        assertEquals(2, notifications.shown.size)
    }

    @Test
    fun `a call that began before the locking, or that this phone reports, is announced once`() = runBlocking {
        phone.receive(started("c1"))
        phone.lock()
        phone.receive(ended("c1"))
        assertEquals(listOf("c1" to "ThisGuy"), notifications.missed)

        // The user has answered it here.
        phone.queue.add(listOf(started("c2")), quiet = false)
        phone.queue.add(listOf(ended("c2", CallEndReason.FAILED).copy(telecomId = "telecom-2")), quiet = true)
        phone.receive(started("c2"), ended("c2", CallEndReason.FAILED))
        phone.unlock()
        phone.receive(ended("c1"), ended("c2", CallEndReason.FAILED))
        assertEquals(1, notifications.missed.size)
        assertEquals("c2", phone.db.callDao().byTelecomId("telecom-2")?.callId)
        // They stay for a day.
        assertEquals(setOf("c1", "c2"), phone.phone.waitingDao().all().map { it.callId }.toSet())
        phone.later = TimeUnit.DAYS.toMillis(1) + 1_000
        phone.queue.settle()
        assertEquals(emptyList<Any>(), phone.phone.waitingDao().all())
        assertEquals(2, phone.db.callDao().all().size)
    }

    @Test
    fun `merging again after a break changes nothing`() = runBlocking {
        phone.lock()
        phone.receive(message("m1"), QueueItem.NewMessage(outbound("m2", MessageStatus.SENT)), started("c1"), ended("c1"))
        val rows = phone.phone.waitingDao().all()
        val news = merge(phone.db, rows)
        assertEquals(listOf("m1"), news.messages.map { it.text })
        val stored = phone.stored()
        // The text takes its place in the notification once more.
        assertEquals(listOf(true), merge(phone.db, rows).also { assertEquals(0, it.missed.size) }.messages.map { it.announced })
        phone.unlock()
        assertEquals(stored, phone.stored())
    }

    @Test
    fun `a sync confirms, sends and fetches, but neither reports read marks nor changes the keys`() = runBlocking {
        phone.receive(message("read"))
        phone.messages.markRead(THREAD)
        val picture = File(phone.context.cacheDir, "a.jpg").apply { writeText("picture to send") }
        phone.messages.send(THREAD, "text", listOf(OutgoingAttachment(Uri.fromFile(picture), "image/jpeg", "a.jpg")))
        phone.lock()
        val entry = backend.put(QueueItem.NewMessage(inbound("m1", "look", files = 1)))
        backend.putFile(entry, 0, "picture that came")
        backend.rotateDue = true
        val keys = phone.identity.publicKey to phone.identity.contentKey
        assertTrue(phone.sync.run())

        assertEquals(emptyList<Any>(), backend.entries)
        assertEquals(phone.last(), phone.state().confirmed)
        assertEquals(listOf("a.jpg" to "picture to send"), backend.sentFiles.single())
        assertEquals(emptyList<Any>(), phone.phone.outboxDao().all() + phone.phone.fileDao().all())
        assertEquals(emptyList<Any>(), backend.readMarks)
        assertEquals(keys, phone.identity.publicKey to phone.identity.contentKey)

        phone.unlock()
        backend.rotateDue = true
        phone.receive(message("m2"))
        assertTrue(phone.sync.run())
        assertEquals("picture that came", phone.picture("m1"))
        val sent = phone.thread().single { it.text == "text" }
        assertEquals(MessageStatus.SENT to "picture to send", sent.status to phone.picture(sent.id))
        assertEquals(listOf(listOf("read")), backend.readMarks)
        assertNotEquals(keys, phone.identity.publicKey to phone.identity.contentKey)
    }

    @Test
    fun `a text that is refused or too old while the phone is locked is not sent afterwards`() = runBlocking {
        phone.messages.send(THREAD, "refused", emptyList())
        phone.messages.send(OTHER, "old", emptyList())
        val (refused, old) = phone.phone.outboxDao().all()
        phone.phone.outboxDao().put(old.copy(sentAt = old.sentAt - TimeUnit.DAYS.toMillis(31)))
        phone.lock()
        backend.sendErrors += BackendException(400, "invalid_request", "")
        assertTrue(phone.sync.run())
        assertEquals(listOf("refused"), backend.sendCalls.map { it.second.text })
        phone.unlock()
        for (id in listOf(refused.messageId, old.messageId)) {
            assertEquals(MessageStatus.FAILED to 0, phone.db.messageDao().byIds(listOf(id)).single().let { it.status to it.attempt })
        }
        phone.messages.retry(old.messageId)
        assertTrue(phone.sync.run())
        assertEquals(1, backend.sendCalls.last().second.attempt)
        assertEquals(MessageStatus.SENT, phone.thread(OTHER).single().status)
        // Another phone with a copy of it has sent it after all.
        phone.receive(QueueItem.NewStatus(refused.messageId, 1, MessageStatus.DELIVERED))
        assertEquals(MessageStatus.DELIVERED, phone.thread().single().status)
    }

    /** Broken off between the two databases: it is not in the messages yet. */
    @Test
    fun `a text that is only in the outbox is sent and comes back`() = runBlocking {
        phone.phone.outboxDao().put(Outgoing("m1", THREAD, "hello", emptyList(), System.currentTimeMillis(), attempt = 1))
        assertTrue(phone.sync.run())
        assertEquals("hello" to MessageStatus.SENT, phone.thread().single().let { it.text to it.status })
        assertEquals(emptyList<Any>(), phone.phone.outboxDao().all())
    }

    @Test
    fun `a new process on a locked phone announces, and the messages come with the unlocking`() = runBlocking {
        phone.receive(message("before"))
        phone.close()
        phone.lock()
        val new = TestPhone(name = phone.name).also(phones::add)
        assertNull(new.vault.open())
        new.backend.last = new.last()
        new.receive(message("m1"))
        assertEquals(listOf<String?>(null), new.notifications.shown.map { it.text })
        // The Keystore may hear of the unlocking later than the app.
        setLocked(false)
        TestEncryption.keystoreLocked = true
        assertNull(new.vault.open())
        TestEncryption.keystoreLocked = false
        new.unlock()
        assertEquals(listOf("before", "m1"), new.messages.messages(THREAD).first().map { it.text })
    }

    /** From a backend that did not have the content key yet. */
    @Test
    fun `a message in one part does not show its text either`() = runBlocking {
        phone.lock()
        phone.queue.accept(backend.put(message("m1"), contentKey = null))
        assertEquals(listOf<String?>(null), notifications.shown.map { it.text })
        phone.unlock()
        assertEquals(listOf("m1"), notifications.filledIn)
    }

    @Test
    fun `what cannot be opened is reported, its content after the unlocking`() = runBlocking {
        phone.lock()
        val other = SealingKey.generate().publicKey
        phone.queue.accept(backend.put(message("m1"), contentKey = other))
        assertEquals(emptyList<Notice>(), notifications.notices)
        phone.unlock()
        assertEquals(listOf(Notice.UNREADABLE_ENTRY), notifications.notices)
        assertNull(phone.thread().single().text)
        // The notification keeps "New message".
        assertEquals(listOf<String?>(null), notifications.filledIn)

        phone.queue.accept(backend.put(message("m2"), contentKey = other))
        assertEquals(listOf<String?>(null, null), notifications.shown.map { it.text })
    }

    /** As somebody could who carries the push: both parts are sealed, but by themselves. */
    @Test
    fun `a content of another message, or none, is reported and not shown`() = runBlocking {
        phone.receive(message("m1"))
        val content = backend.entries.single().content
        phone.queue.accept(backend.put(message("m2")).copy(content = content))
        phone.queue.accept(backend.put(message("m3")).copy(contentKeyId = null, content = null))
        assertEquals(listOf("m1", null, null), phone.thread().map { it.text })
        assertEquals(listOf("m1", null, null), notifications.shown.map { it.text })
        assertEquals(List(2) { Notice.UNREADABLE_ENTRY }, notifications.notices)
    }

    @Test
    fun `the databases have keys of their own, and a lost one is no reason for a new one`() = runBlocking {
        val files = listOf(AppDatabase.NAME, PhoneDatabase.NAME).map { File(phone.context.noBackupFilesDir, "$it.key") }
        assertFalse(files[0].readBytes().contentEquals(files[1].readBytes()))
        phone.close()
        files[0].delete()
        val failure = runCatching { openMessages(phone.context, TestEncryption) }.exceptionOrNull()
        assertTrue("$failure", failure is IllegalStateException)
        // Damaged is not the same as locked.
        files[1].writeBytes(ByteArray(60))
        assertTrue(runCatching { PhoneDatabase.open(phone.context, TestEncryption) }.exceptionOrNull() is GeneralSecurityException)
        phones -= phone
    }
}
