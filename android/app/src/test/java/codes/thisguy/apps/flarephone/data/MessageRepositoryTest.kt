package codes.thisguy.apps.flarephone.data

import android.net.Uri
import codes.thisguy.apps.flarephone.backend.Message
import codes.thisguy.apps.flarephone.backend.MessageStatus
import codes.thisguy.apps.flarephone.backend.QueueItem
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class MessageRepositoryTest {
    private val phone = TestPhone()
    private val repository = phone.messages

    @After
    fun tearDown() = phone.close()

    private suspend fun receive(message: Message) =
        assertTrue(phone.queue.accept(phone.backend.put(QueueItem.NewMessage(message))))

    @Test
    fun `a message is stored as queued and asks to be sent`() = runBlocking {
        repository.send(THREAD, "hello", emptyList())
        val message = phone.thread().single()
        assertEquals(MessageStatus.QUEUED to 1, message.status to message.attempt)
        assertEquals(1, phone.syncRequests)
    }

    @Test
    fun `what is stored of a text and its picture shows neither`() = runBlocking {
        val picture = File(phone.context.cacheDir, "a.jpg").apply { writeText("a private picture") }
        repository.send(THREAD, "look", listOf(OutgoingAttachment(Uri.fromFile(picture), "image/jpeg", "a.jpg")))
        val message = phone.thread().single()
        assertEquals("a private picture", phone.picture(message.id))
        assertFalse(phone.context.mediaFile(message.id, 0).readBytes().decodeToString().contains("private"))
    }

    @Test
    fun `only a failed message is sent again, as the next attempt and as the newest`() = runBlocking {
        receive(outbound("m1", MessageStatus.FAILED))
        receive(outbound("m2", MessageStatus.SENT))
        repository.retry("m1")
        repository.retry("m2")
        assertEquals(
            listOf(Triple("m2", 1, MessageStatus.SENT), Triple("m1", 2, MessageStatus.QUEUED)),
            phone.thread().map { Triple(it.id, it.attempt, it.status) },
        )
    }

    @Test
    fun `tapping a failed message twice sends it once`() = runBlocking {
        suspend fun queued() = phone.phone.outboxDao().all().map { it.messageId to it.attempt }
        receive(outbound("m1", MessageStatus.FAILED))
        repeat(2) { repository.retry("m1") }
        assertEquals(listOf("m1" to 2), queued())

        val ids = List(20) { "t$it" }
        ids.forEach { receive(outbound(it, MessageStatus.FAILED)) }
        ids.flatMap { listOf(it, it) }.map { launch(Dispatchers.Default) { repository.retry(it) } }.joinAll()
        assertEquals((ids + "m1").map { it to 2 }.toSet(), queued().toSet())
        assertEquals(setOf(MessageStatus.QUEUED to 2), phone.thread().map { it.status to it.attempt }.toSet())
    }

    @Test
    fun `what was sent is in no file of the phone database any more`() = runBlocking {
        fun files() = phone.context.getDatabasePath(PhoneDatabase.NAME).run { parentFile!!.listFiles { it.name.startsWith(name) }!! }
        fun holding(text: String) = files().filter { text in it.readBytes().decodeToString() }.map { it.name }
        repository.send(THREAD, "a private text", emptyList())
        assertEquals(listOf(PhoneDatabase.NAME), holding("a private text"))
        assertTrue(phone.sync.run())
        assertEquals(emptyList<String>(), holding("a private text"))
        assertFalse(files().any { it.name.endsWith("-wal") })
    }

    @Test
    fun `an answer that comes after the queue, or to an earlier attempt, changes nothing`() = runBlocking {
        suspend fun sent(attempt: Int) = phone.queue.finish(Outgoing("m1", THREAD, "m1", emptyList(), 20, attempt), MessageStatus.SENT)
        receive(outbound("m1", MessageStatus.DELIVERED))
        sent(attempt = 1)
        assertEquals(MessageStatus.DELIVERED, phone.thread().single().status)

        receive(outbound("m1", MessageStatus.FAILED))
        repository.retry("m1")
        sent(attempt = 1)
        assertEquals(MessageStatus.QUEUED, phone.thread().single().status)
        // It will be sent all the same.
        assertEquals(listOf(2), phone.phone.outboxDao().all().map { it.attempt })
    }

    @Test
    fun `a message is queued even if the screen is left while its attachment is being copied`() = runBlocking {
        val reading = CompletableDeferred<Unit>()
        val finish = CountDownLatch(1)
        val uri = Uri.parse("content://cloud/photo")
        shadowOf(phone.context.contentResolver).registerInputStreamSupplier(uri) {
            reading.complete(Unit)
            finish.await()
            "picture".byteInputStream()
        }
        val screen = launch(Dispatchers.Default) {
            repository.send(THREAD, "look", listOf(OutgoingAttachment(uri, "image/jpeg", null)))
        }
        reading.await()
        screen.cancel()
        finish.countDown()

        val message = withTimeout(5_000) { repository.messages(THREAD).first { it.isNotEmpty() } }.single()
        assertEquals("picture", phone.picture(message.id))
    }

    @Test
    fun `a message whose attachment cannot be copied is not queued and leaves no file`() = runBlocking {
        val good = File(phone.context.cacheDir, "a.jpg").apply { writeText("A") }
        val attachments = listOf(good, File(phone.context.cacheDir, "missing.jpg"))
            .map { OutgoingAttachment(Uri.fromFile(it), "image/jpeg", it.name) }
        assertTrue(runCatching { repository.send(THREAD, null, attachments) }.isFailure)
        assertTrue(phone.thread().isEmpty() && phone.phone.outboxDao().all().isEmpty())
        assertEquals(0, phone.context.mediaFile("x", 0).parentFile!!.list()!!.size)
    }

    @Test
    fun `conversations show their newest message, are sorted by it, and count what is unread`() = runBlocking {
        repository.send(THREAD, "first", emptyList())
        repository.send(OTHER, "second", emptyList())
        assertEquals(listOf(OTHER, THREAD), repository.conversations.first().map { it.id })

        receive(inbound("in-1", "third", sentAt = Long.MAX_VALUE - 1))
        receive(inbound("in-2", null, files = 1, sentAt = Long.MAX_VALUE))

        val conversations = repository.conversations.first()
        assertEquals(listOf(THREAD, OTHER), conversations.map { it.id })
        assertEquals(listOf("Photo", "second"), conversations.map { it.snippet })
        assertEquals(listOf(2, 0), conversations.map { it.unreadCount })
        assertEquals(listOf(REMOTE, "+12025550142"), conversations.last().participants)
    }

    @Test
    fun `reading removes the notification, and only news is reported`() = runBlocking {
        receive(inbound("m1"))
        repository.markRead(THREAD)
        assertEquals(1, phone.syncRequests)
        assertEquals(0, repository.conversations.first().single().unreadCount)
        repository.markRead(THREAD)
        assertEquals(1, phone.syncRequests)
        assertEquals(listOf(THREAD, THREAD), phone.notifications.cancelled)
    }
}
