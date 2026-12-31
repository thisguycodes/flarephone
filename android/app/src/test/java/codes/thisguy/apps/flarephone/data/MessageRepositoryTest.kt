package codes.thisguy.apps.flarephone.data

import android.content.Context
import android.net.Uri
import androidx.room.Room
import codes.thisguy.apps.flarephone.backend.BackendException
import codes.thisguy.apps.flarephone.backend.ChangesPage
import codes.thisguy.apps.flarephone.backend.MediaRef
import codes.thisguy.apps.flarephone.backend.Message
import codes.thisguy.apps.flarephone.backend.MessageDirection
import codes.thisguy.apps.flarephone.backend.MessageStatus
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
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
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class MessageRepositoryTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val backend = FakeBackend()
    private val notifications = RecordingNotifications()
    private var syncRequests = 0
    private var now = 5_000_000L
    private val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
    private val repository = MessageRepository(
        context, db, backend, notifications, CoroutineScope(SupervisorJob()),
        requestSync = { syncRequests++ },
        clock = { now++ },
    )

    @After
    fun tearDown() = db.close()

    private suspend fun thread(id: String = THREAD) = repository.messages(id).first()

    private suspend fun statuses() = thread().map { it.status }

    private fun picked(name: String, content: String) =
        OutgoingAttachment(Uri.fromFile(File(context.cacheDir, name).apply { writeText(content) }), "image/jpeg", name)

    /** [messages] arrive through the change feed. */
    private suspend fun receive(vararg messages: Message) {
        backend.changes[db.syncStateDao().get()?.cursor] = ChangesPage(messages.toList(), cursor = "c${now++}", hasMore = false)
        ChangeSync(db, backend, FakeSession(), notifications, FakeContactNames(), onComplete = {}).sync()
    }

    private fun inbound(id: String, text: String?, vararg media: MediaRef) = Message(
        id, "line1", MessageDirection.INBOUND, REMOTE, listOf(REMOTE), text, media.toList(), MessageStatus.RECEIVED, sentAt = now++,
    )

    private fun rejection() = BackendException(400, "invalid_request", "bad destination")

    @Test
    fun `a message is stored as queued, sent once, and then reported by the feed`() = runBlocking {
        repository.send(THREAD, "hello", emptyList())

        val id = thread().single().id
        assertEquals(listOf(MessageStatus.QUEUED), statuses())
        assertEquals(1, syncRequests)
        assertTrue(backend.sendCalls.isEmpty())

        assertTrue(repository.sendQueued())
        assertTrue(repository.sendQueued())

        val (sentId, request) = backend.sendCalls.single()
        assertEquals(id, sentId)
        assertEquals("line1", request.lineId)
        assertEquals(listOf(REMOTE), request.to)
        assertEquals("hello", request.text)
        assertEquals(listOf(MessageStatus.SENT), statuses())

        receive(inbound(id, "hello").copy(direction = MessageDirection.OUTBOUND, status = MessageStatus.DELIVERED))
        assertEquals(listOf(MessageStatus.DELIVERED), statuses())
    }

    @Test
    fun `a temporary failure holds back its conversation only, and the same id is sent again`() = runBlocking {
        repository.send(THREAD, "one", emptyList())
        repository.send(THREAD, "two", emptyList())
        repository.send(OTHER, "other", emptyList())
        backend.sendErrors += FakeBackend.networkError()

        assertFalse(repository.sendQueued())
        assertEquals(listOf("one", "other"), backend.sendCalls.map { it.second.text })
        assertEquals(listOf(MessageStatus.QUEUED, MessageStatus.QUEUED), statuses())

        backend.sendCalls.clear()
        assertTrue(repository.sendQueued())
        assertEquals(thread().map { it.id }, backend.sendCalls.map { it.first })
        assertEquals(listOf("one", "two"), backend.sendCalls.map { it.second.text })
    }

    @Test
    fun `a job that replaces the running one does not start its upload again`() = runBlocking {
        val upload = CompletableDeferred<Unit>()
        backend.onSend = { upload.await() }
        repository.send(THREAD, "photo", listOf(picked("a.jpg", "A")))
        val replaced = launch(start = CoroutineStart.UNDISPATCHED) { repository.sendQueued() }
        withTimeout(5_000) { while (backend.sendCalls.isEmpty()) delay(5) }
        replaced.cancel()

        val next = async(start = CoroutineStart.UNDISPATCHED) { repository.sendQueued() }
        upload.complete(Unit)
        assertTrue(next.await())
        assertEquals(1, backend.sendCalls.size)
        assertEquals(listOf(MessageStatus.SENT), statuses())
    }

    @Test
    fun `a rejected message fails without blocking the ones behind it, and can be sent again`() = runBlocking {
        repository.send(THREAD, "one", listOf(picked("1.jpg", "first")))
        repository.send(THREAD, "two", emptyList())
        backend.sendErrors += rejection()

        assertTrue(repository.sendQueued())
        assertEquals(listOf(MessageStatus.FAILED, MessageStatus.SENT), statuses())

        val failed = thread().first()
        repository.retry(failed.id)

        // Written again, so it is the newest now.
        assertEquals(listOf("two", "one"), thread().map { it.text })
        assertTrue(repository.sendQueued())
        assertEquals(failed.id, backend.sendCalls.last().first)
        assertEquals(listOf("1.jpg" to "first"), backend.sentFiles.last())
        assertEquals(listOf(MessageStatus.SENT, MessageStatus.SENT), statuses())
    }

    @Test
    fun `a message that failed at the backend is sent again without its files`() = runBlocking {
        receive(
            inbound("m1", null, MediaRef("media-1", "image/png"))
                .copy(direction = MessageDirection.OUTBOUND, status = MessageStatus.FAILED),
        )
        repository.retry("m1")
        assertTrue(repository.sendQueued())
        assertEquals("m1", backend.sendCalls.single().first)
        assertTrue(backend.sentFiles.single().isEmpty())
    }

    @Test
    fun `retry ignores messages that have not failed`() = runBlocking {
        receive(inbound("m1", "hello").copy(direction = MessageDirection.OUTBOUND, status = MessageStatus.SENT))
        repository.retry("m1")
        assertEquals(listOf(MessageStatus.SENT), statuses())
    }

    @Test
    fun `an answer that comes after the feed changes nothing`() = runBlocking {
        repository.send(THREAD, "hello", emptyList())
        val id = thread().single().id
        receive(inbound(id, "hello").copy(direction = MessageDirection.OUTBOUND, status = MessageStatus.DELIVERED))
        db.messageDao().settle(id, MessageStatus.SENT)
        assertEquals(listOf(MessageStatus.DELIVERED), statuses())
    }

    @Test
    fun `a message is queued even if the screen is left while its attachment is being copied`() = runBlocking {
        val reading = CompletableDeferred<Unit>()
        val finish = CountDownLatch(1)
        val uri = Uri.parse("content://cloud/photo")
        shadowOf(context.contentResolver).registerInputStreamSupplier(uri) {
            reading.complete(Unit)
            finish.await()
            byteArrayOf(1, 2).inputStream()
        }
        val screen = launch(Dispatchers.Default) {
            repository.send(THREAD, "look", listOf(OutgoingAttachment(uri, "image/jpeg", null)))
        }
        reading.await()
        screen.cancel()
        finish.countDown()

        val message = withTimeout(5_000) { repository.messages(THREAD).first { it.isNotEmpty() } }.single()
        assertEquals(2, File(message.attachments.single().localPath!!).length())
    }

    @Test
    fun `attachments are copied and sent in order, and a missing one fails the message`() = runBlocking {
        val names = listOf("1.jpg", "2.jpg", "3.jpg")
        repository.send(THREAD, null, names.map { picked(it, "content of $it") })
        names.forEach { File(context.cacheDir, it).delete() }
        assertEquals("Photo", repository.conversations.first().single().snippet)

        assertTrue(repository.sendQueued())
        assertEquals(names.map { it to "content of $it" }, backend.sentFiles.single())

        repository.send(THREAD, "gone", listOf(picked("4.jpg", "")))
        File(thread().last().attachments.single().localPath!!).delete()
        assertTrue(repository.sendQueued())
        assertEquals(MessageStatus.FAILED, thread().last().status)
        assertEquals(1, backend.sendCalls.size)
    }

    @Test
    fun `conversations show their newest message, are sorted by it, and count what is unread`() = runBlocking {
        receive()
        repository.send(THREAD, "first", emptyList())
        repository.send(OTHER, "second", emptyList())
        assertEquals(listOf(OTHER, THREAD), repository.conversations.first().map { it.id })

        receive(inbound("in-1", "third"), inbound("in-2", null, MediaRef("media-1", "video/mp4")))

        val conversations = repository.conversations.first()
        assertEquals(listOf(THREAD, OTHER), conversations.map { it.id })
        assertEquals(listOf("Video", "second"), conversations.map { it.snippet })
        assertEquals(listOf(2, 0), conversations.map { it.unreadCount })
        assertEquals(listOf(REMOTE, "+12025550142"), conversations.last().participants)

        repository.markRead(THREAD)
        assertEquals(listOf(0, 0), repository.conversations.first().map { it.unreadCount })
        assertEquals(listOf(THREAD), notifications.cancelled)
    }

    private companion object {
        const val REMOTE = "+12025550123"
        const val THREAD = "line1:$REMOTE"
        const val OTHER = "line1:$REMOTE,+12025550142"
    }
}
